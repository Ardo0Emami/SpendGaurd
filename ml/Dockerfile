# Build context: ml/   (docker build -f service/Dockerfile ... is not needed; this file lives in ml/)
# Models: either bake a trained artifact (ml/artifacts/<version>/ must exist) or mount a read-only volume at /models
# and build with --build-arg MODEL_SRC=none.
FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PYTHONPATH=/app MODEL_DIR=/models
# OS security patches released after the base image was built (Trivy gate)
RUN apt-get update && apt-get -y --no-install-recommends upgrade && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY spendguard_features spendguard_features
COPY service service
RUN useradd --system --uid 10001 --no-create-home app && mkdir /models
ARG MODEL_SRC=artifacts
COPY ${MODEL_SRC}/ /models/
USER 10001
EXPOSE 8000
HEALTHCHECK --interval=15s --timeout=3s --retries=3 CMD python -c "import urllib.request,sys;sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/healthz',timeout=2).status==200 else 1)"
# ML_SERVICE_TOKEN is required at runtime (service refuses to start without it).
CMD ["uvicorn", "service.app:app_factory", "--factory", "--host", "0.0.0.0", "--port", "8000"]
