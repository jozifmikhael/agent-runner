FROM python:3.12-slim-trixie@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
RUN groupadd --system --gid 10001 worker \
    && useradd --system --uid 10001 --gid 10001 --no-create-home worker
WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt
COPY *.py ./
USER 10001:10001
# The worker serves nothing, so there is nothing to probe: a crash exits and the restart policy
# restarts it, and a hang loses its lease and the run is requeued.
HEALTHCHECK NONE
ENTRYPOINT ["python", "worker.py"]
