"""FastAPI inference service: POST /v1/score, /v1/models, /v1/models/{version}/verify, /healthz, /readyz."""
from __future__ import annotations

import hmac
import json
import logging
import os
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from typing import Any

from fastapi import FastAPI, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field, ValidationError

import spendguard_features as sf
from spendguard_features.bundle import BundleError, evidence_hash, parse_bundle
from spendguard_features.features import InsufficientHistory, compute_features

from .errors import ServiceError
from .store import SHA_RE, VERSION_RE, ModelStore

BODY_LIMIT = 1_000_000
COMPUTE_BUDGET_S = 3.0
log = logging.getLogger("spendguard.ml")


class JsonFormatter(logging.Formatter):
    FIELDS = ("correlationId", "requestId", "modelVersion", "outcome", "code", "serviceLatencyMs", "nHistory",
              "nPeers", "qualified", "qualifiers", "path")

    def format(self, record):
        d = {"ts": datetime.fromtimestamp(record.created, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z",
             "level": record.levelname, "msg": record.getMessage()}
        d.update({k: getattr(record, k) for k in self.FIELDS if hasattr(record, k)})
        return json.dumps(d, separators=(",", ":"))


def _setup_logging(level: str):
    if not log.handlers:
        h = logging.StreamHandler(sys.stdout)
        h.setFormatter(JsonFormatter())
        log.addHandler(h)
        log.propagate = False
    log.setLevel(level)


# ---------------------------------------------------------------- wire models (extra fields forbidden)
class _M(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class Expense(_M):
    transactionDate: str
    category: str
    merchantNormalized: str
    amount: str
    currency: str
    country: str


class HistRow(_M):
    transactionDate: str
    submittedAt: str
    category: str
    merchantNormalized: str
    amount: str
    currency: str


class EmpHist(_M):
    windowDays: int
    cap: int
    truncated: bool
    rows: list[HistRow]


class PeerSample(_M):
    category: str
    currency: str
    windowDays: int
    cap: int
    truncated: bool
    amounts: list[str]


class MerchantStats(_M):
    windowDays: int
    merchantCount: int
    totalCount: int


class Bundle(_M):
    schema_: str = Field(alias="schema")
    featureSchema: str
    asOf: str
    expense: Expense
    employeeHistory: EmpHist
    peerSample: PeerSample
    tenantMerchantStats: MerchantStats


class ScoreRequest(_M):
    requestId: str = Field(min_length=1, max_length=128)
    modelVersion: str
    expectedSha256: str
    bundle: Bundle


class VerifyRequest(_M):
    expectedSha256: str


def problem(err: ServiceError, cid: str) -> JSONResponse:
    body = {"type": "about:blank", "title": err.code, "status": err.status, "code": err.code, "detail": err.detail}
    return JSONResponse(body, status_code=err.status, media_type="application/problem+json",
                        headers={"X-Correlation-Id": cid})


def create_app(model_dir: str | None = None, token: str | None = None) -> FastAPI:
    model_dir = model_dir if model_dir is not None else os.environ.get("MODEL_DIR", "/models")
    token = token if token is not None else os.environ.get("ML_SERVICE_TOKEN", "")
    if not token:
        raise RuntimeError("ML_SERVICE_TOKEN must be set")  # fail closed: never run unauthenticated
    _setup_logging(os.environ.get("LOG_LEVEL", "INFO"))
    store = ModelStore(model_dir, int(os.environ.get("MODEL_CACHE_SIZE", "3")))
    sem = threading.BoundedSemaphore(int(os.environ.get("MAX_CONCURRENCY", "8")))
    app = FastAPI(title="SpendGuard ML service", version=sf.__version__)
    app.state.store = store

    def authorize(request: Request):
        h = request.headers.get("authorization", "")
        if not h.lower().startswith("bearer ") or not h[7:].strip():
            raise ServiceError("UNAUTHORIZED", "bearer token required", 401)
        if not hmac.compare_digest(h[7:].strip().encode(), token.encode()):
            raise ServiceError("UNAUTHORIZED", "invalid token", 403)

    def cid_of(request: Request) -> str:
        return request.headers.get("x-correlation-id") or uuid.uuid4().hex

    @app.exception_handler(ServiceError)
    async def _svc(request: Request, exc: ServiceError):
        return problem(exc, cid_of(request))

    @app.exception_handler(Exception)
    async def _unexpected(request: Request, exc: Exception):
        log.error("unexpected error", extra={"correlationId": cid_of(request), "outcome": "ERROR", "code": "INTERNAL_ERROR",
                                             "path": request.url.path})
        return problem(ServiceError("INTERNAL_ERROR", "unexpected error"), cid_of(request))

    def guarded(fn, *a):
        if not sem.acquire(blocking=False):
            raise ServiceError("OVERLOADED", "concurrency limit reached")
        try:
            return fn(*a)
        finally:
            sem.release()

    # ------------------------------------------------------------------ routes
    @app.get("/healthz")
    async def healthz():
        return {"status": "UP"}

    @app.get("/readyz")
    async def readyz():
        if store.readable():
            return {"status": "READY"}
        return JSONResponse({"status": "NOT_READY", "code": "STORE_UNAVAILABLE"}, status_code=503)

    @app.get("/v1/models")
    async def models(request: Request):
        authorize(request)
        return JSONResponse({"models": store.list()}, headers={"X-Correlation-Id": cid_of(request)})

    @app.post("/v1/models/{version}/verify")
    async def verify(version: str, request: Request):
        authorize(request)
        cid = cid_of(request)
        raw = await request.body()
        try:
            req = VerifyRequest.model_validate_json(raw)
        except ValidationError:
            raise ServiceError("INVALID_BUNDLE", "body must be {\"expectedSha256\": <sha256>}") from None
        from .fixtures import smoke_bundle

        def work():
            lm = store.get(version, req.expectedSha256, force=True)
            try:
                res = compute_features(parse_bundle(smoke_bundle()), lm.model.categories or sf.CATEGORIES)
                s = lm.model.score(res.vector())
                if s != s or s in (float("inf"), float("-inf")):
                    raise ValueError("non-finite")
            except Exception:
                raise ServiceError("MODEL_INCOMPATIBLE", "smoke score failed") from None
            m = lm.metadata
            return {"status": "OK", "metadata": {
                "version": version, "modelType": m["modelType"], "sha256": lm.sha256,
                "featureSchemaVersion": m["featureSchemaVersion"], "threshold": m["threshold"],
                "thresholdQuality": m.get("thresholdQuality"), "scoreSemantics": m["scoreSemantics"],
                "synthetic": m.get("synthetic", True), "smokeScore": s}}

        out = await run_in_threadpool(guarded, work)
        log.info("verify", extra={"correlationId": cid, "modelVersion": version, "outcome": "OK", "path": request.url.path})
        return JSONResponse(out, headers={"X-Correlation-Id": cid})

    @app.post("/v1/score")
    async def score(request: Request):
        authorize(request)
        cid, t0 = cid_of(request), time.perf_counter()
        raw = await request.body()
        ctx: dict = {"correlationId": cid}
        try:
            if len(raw) > BODY_LIMIT:
                raise ServiceError("INVALID_BUNDLE", "request body exceeds 1 MB")
            out = await run_in_threadpool(guarded, _score_sync, raw, ctx, t0)
        except ServiceError as e:
            log.info("score failed", extra={**ctx, "outcome": "ERROR", "code": e.code,
                                            "serviceLatencyMs": int((time.perf_counter() - t0) * 1000)})
            raise
        log.info("scored", extra={**ctx, "outcome": "OK", "serviceLatencyMs": out["serviceLatencyMs"],
                                  "qualified": out["qualified"], "qualifiers": out["qualifiers"]})
        return JSONResponse(out, headers={"X-Correlation-Id": cid})

    def _score_sync(raw: bytes, ctx: dict, t0: float) -> dict:
        try:
            req = ScoreRequest.model_validate_json(raw)
        except ValidationError:
            raise ServiceError("INVALID_BUNDLE", "request does not match the evidence-v1 schema") from None
        ctx.update(requestId=req.requestId, modelVersion=req.modelVersion)
        lm = store.get(req.modelVersion, req.expectedSha256)
        bundle = json.loads(raw)["bundle"]
        try:
            parsed = parse_bundle(bundle)
            ctx.update(nHistory=len(parsed.emp_td), nPeers=len(parsed.peers))
            t1 = time.perf_counter()
            res = compute_features(parsed, lm.model.categories or sf.CATEGORIES)
        except BundleError as e:
            raise ServiceError("INVALID_BUNDLE", str(e)[:200]) from None
        except InsufficientHistory as e:
            raise ServiceError("INSUFFICIENT_HISTORY", f"{e.n_peers} peer rows; at least {sf.C.MIN_PEER} required") from None
        vec = res.vector()
        s = lm.model.score(vec)
        if not (s == s) or s in (float("inf"), float("-inf")):
            raise ServiceError("INTERNAL_ERROR", "model produced a non-finite score")  # never a silent zero
        exp = bundle["expense"]
        sig = lm.model.signals(res, vec, s, exp)
        if time.perf_counter() - t1 > COMPUTE_BUDGET_S:
            raise ServiceError("INTERNAL_ERROR", "compute budget exceeded")
        thr = lm.threshold
        return {"requestId": req.requestId, "modelVersion": lm.version, "featureSchema": sf.FEATURE_SCHEMA_VERSION,
                "score": s, "threshold": thr, "riskLevel": "ELEVATED" if s >= thr else "LOW",
                "scoreSemantics": lm.model.semantics, "qualified": bool(res.qualifiers), "qualifiers": res.qualifiers,
                "features": res.values, "signals": sig, "evidenceHash": evidence_hash(bundle),
                "serviceLatencyMs": int((time.perf_counter() - t0) * 1000)}

    app.state.score_sync = _score_sync
    return app


def app_factory() -> FastAPI:  # uvicorn --factory service.app:app_factory
    return create_app()
