ARG BUILD_FROM
FROM $BUILD_FROM
RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 ca-certificates tzdata \
    && rm -rf /var/lib/apt/lists/*
COPY news.py /news.py
CMD ["python3", "-u", "/news.py"]