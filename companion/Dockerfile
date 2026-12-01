# Build from the companion/ directory:  docker build -t tv-companion companion
FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 \
    COMPANION_CONFIG=/data/config.json COMPANION_STATE=/data/state.json
WORKDIR /app
COPY . /app/companion
RUN rm -f /app/companion/config.json /app/companion/state.json \
    && useradd --system --uid 10001 companion && mkdir -p /data && chown companion /data
USER companion
VOLUME ["/data"]
EXPOSE 8787
CMD ["python", "-m", "companion", "serve"]
