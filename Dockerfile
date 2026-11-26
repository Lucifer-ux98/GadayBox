# Runs GadayBox as a server, for phones, tablets or any browser on your network.
# Build:  docker build -t gadaybox .
# Run:    docker run -d -p 5000:5000 -e GADAY_PASSWORD=choose-a-long-password gadaybox
FROM python:3.12-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg aria2 curl unzip ca-certificates \
 && rm -rf /var/lib/apt/lists/*
RUN curl -fsSL https://deno.land/install.sh | DENO_INSTALL=/usr/local sh

WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY *.py ./
COPY static ./static

ENV HOST=0.0.0.0 PORT=5000
EXPOSE 5000
CMD ["python", "app.py"]
