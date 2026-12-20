ARG BUILD_FROM
FROM $BUILD_FROM
RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 squeezelite \
    && rm -rf /var/lib/apt/lists/*
COPY bridge.py /bridge.py
CMD ["python3", "-u", "/bridge.py"]