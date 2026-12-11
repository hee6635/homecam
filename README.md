# 홈캠 (HomeCam)

샤오미 360 카메라(커스텀 펌웨어)를 집 와이파이에서 직접 보고 조종하는 안드로이드 앱.
클라우드 없이 RTSP(H.265) 영상 + HTTP PTZ 조종.

## 설치
1. 폰에서 https://github.com/hee6635/homecam/releases/latest/download/HomeCam.apk 다운로드
2. "출처를 알 수 없는 앱 설치" 허용 후 설치
3. 폰이 카메라와 **같은 와이파이**에 있어야 함
4. 이후 업데이트는 앱을 켤 때 "새 버전이 있어요" → **업데이트** 로 끝

## 기능
- 전체 화면 라이브 영상 (libVLC, 하드웨어 디코딩, 저지연 설정)
- ▲◀▶▼ 조종: 짧게 누르면 한 번, **꾹 누르면 계속 이동**
- `저지연`(substream) ↔ `고화질`(mainstream) 전환
- 📷 스크린샷 → 사진첩 `Pictures/HomeCam`
- ⚙ 설정: 카메라 IP, 포트, 이동량, 영상 버퍼, 좌우/상하 반전
- 연결이 끊기면 자동 재연결

## 기본 접속 정보
| 항목 | 값 |
|---|---|
| 영상 | `rtsp://192.168.50.37:8554/substream` (또는 `mainstream`) |
| 조종 | `http://192.168.50.37:8081/cgi-bin/ptz.cgi?dir=left\|right\|up\|down&steps=5` |

## 빌드
`main` 에 푸시하면 GitHub Actions 가 APK 를 빌드해서 Release 로 올림.
로컬 빌드: Android Studio 로 열거나 `gradle assembleRelease` (Gradle 8.11, JDK 17).
