ARG BUILD_FROM
FROM $BUILD_FROM
RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 python3-venv ffmpeg tzdata \
    && rm -rf /var/lib/apt/lists/*
RUN python3 -m venv /venv \
    && /venv/bin/pip install --no-cache-dir "numpy<2" tflite-runtime openwakeword==0.6.0 \
    && /venv/bin/python -c "import openwakeword.utils as u; u.download_models()"
COPY collector.py /collector.py
RUN /venv/bin/python -m py_compile /collector.py
CMD ["/venv/bin/python", "-u", "/collector.py"]
