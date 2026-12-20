# Fetch Korean news RSS headlines (SBS, Yonhap) every few minutes and publish them to
# Home Assistant as sensor.homecam_news, so the voice assistant can read today's news
# without the Gemini search tool (which the free API quota does not allow).
import json
import os
import re
import time
import urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime
from email.utils import parsedate_to_datetime

OPTS = json.load(open("/data/options.json", encoding="utf-8"))
INTERVAL = int(OPTS.get("interval_minutes", 30)) * 60
PER_SECTION = int(OPTS.get("per_section", 6))
TOKEN = os.environ.get("SUPERVISOR_TOKEN", "")
if not TOKEN:
    # under s6-overlay the add-on token is kept here rather than in our environment
    for p in ("/run/s6/container_environment/SUPERVISOR_TOKEN", "/var/run/s6/container_environment/SUPERVISOR_TOKEN"):
        try:
            TOKEN = open(p).read().strip()
            break
        except OSError:
            pass
os.environ["TZ"] = OPTS.get("timezone", "Asia/Seoul")
time.tzset()

# Google News answers this home network with "unusual traffic", so use broadcaster feeds.
SBS = "https://news.sbs.co.kr/news/SectionRssFeed.do?plink=RSSREADER&sectionId="
SECTIONS = {
    "주요": ("SBS", "https://news.sbs.co.kr/news/headlineRssFeed.do?plink=RSSREADER"),
    "최신": ("연합뉴스", "https://www.yna.co.kr/rss/news.xml"),
    "정치": ("SBS", SBS + "01"),
    "경제": ("SBS", SBS + "02"),
    "사회": ("SBS", SBS + "03"),
    "국제": ("SBS", SBS + "07"),
    "문화생활날씨": ("SBS", SBS + "08"),
    "스포츠": ("SBS", SBS + "09"),
    "연예": ("SBS", SBS + "14"),
}
SKIP = re.compile(r"^(클로징|오프닝|\[부고\]|\[인사\]|\[게시판\]|\[모멘트\])")


def log(msg):
    print(datetime.now().strftime("%H:%M:%S"), msg, flush=True)


def fetch(src, url):
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=20) as r:
        root = ET.fromstring(r.read())
    out = []
    for item in root.iter("item"):
        title = re.sub(r"\s+", " ", (item.findtext("title") or "").strip())
        if not title or SKIP.match(title):
            continue
        when = ""
        try:
            when = parsedate_to_datetime(item.findtext("pubDate")).astimezone().strftime("%m/%d %H:%M")
        except Exception:
            pass
        out.append({"title": title, "source": src, "time": when})
        if len(out) >= PER_SECTION:
            break
    return out


def publish(attrs, state):
    body = json.dumps({"state": state, "attributes": attrs}).encode()
    req = urllib.request.Request(
        "http://supervisor/core/api/states/sensor.homecam_news",
        data=body,
        method="POST",
        headers={"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=20) as r:
        r.read()


while True:
    attrs = {"friendly_name": "홈캠 뉴스", "icon": "mdi:newspaper"}
    n = 0
    for name, (src, url) in SECTIONS.items():
        try:
            items = fetch(src, url)
            attrs[name] = [f"{i['title']} ({i['source']}, {i['time']})" for i in items]
            n += len(items)
        except Exception as e:
            log(f"{name}: {e}")
    if n:
        try:
            publish(attrs, datetime.now().strftime("%Y-%m-%d %H:%M"))
            log(f"published {n} headlines")
        except Exception as e:
            log(f"publish failed: {e}")
    time.sleep(INTERVAL)
