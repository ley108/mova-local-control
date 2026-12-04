FROM python:3.11-slim

WORKDIR /app
COPY requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir -r /tmp/requirements.txt

COPY app/ /app/

ENV DATA_DIR=/data \
    OPTIONS_FILE=/data/options.json \
    PYTHONUNBUFFERED=1

EXPOSE 19974 13267 8443 19980 8099
CMD ["python", "/app/main.py"]
