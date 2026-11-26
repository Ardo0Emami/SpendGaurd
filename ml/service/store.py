"""Model store: hash-verified loading, LRU of versions, single-flight loads, negative cache (08 section 5.4)."""
from __future__ import annotations

import hashlib
import io
import json
import os
import re
import threading
import time
from collections import OrderedDict
from dataclasses import dataclass
from pathlib import Path

import joblib
import numpy as np
import sklearn

from spendguard_features import FEATURE_NAMES, FEATURE_SCHEMA_VERSION
from spendguard_features.model import ScoringModel

from .errors import ServiceError

VERSION_RE = re.compile(r"^(zbase|iforest|hgb)-\d{4}\.\d{1,2}\.\d{1,3}$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")


@dataclass
class LoadedModel:
    version: str
    sha256: str
    metadata: dict
    model: ScoringModel

    @property
    def threshold(self) -> float:
        return float(self.metadata["threshold"])


def _mm(v: str) -> str:
    return ".".join(str(v).split(".")[:2])


class ModelStore:
    def __init__(self, root, capacity: int = 3, negative_ttl: float = 30.0, clock=time.monotonic):
        self.root = Path(root)
        self.capacity = max(1, capacity)
        self.negative_ttl = negative_ttl
        self.clock = clock
        self._lru: OrderedDict = OrderedDict()
        self._neg: dict = {}
        self._locks: dict = {}
        self._guard = threading.Lock()

    # -------------------------------------------------------------- public
    def get(self, version: str, expected_sha: str, force: bool = False) -> LoadedModel:
        if not VERSION_RE.match(version or ""):
            raise ServiceError("INVALID_BUNDLE", "modelVersion does not match the version pattern")
        if not SHA_RE.match(expected_sha or ""):
            raise ServiceError("INVALID_BUNDLE", "expectedSha256 must be 64 lowercase hex characters")
        key = (version, expected_sha)
        if not force:
            hit = self._cached(version, expected_sha)
            if hit:
                return hit
            neg = self._neg.get(key)
            if neg and neg[0] > self.clock():
                raise ServiceError(neg[1].code, neg[1].detail)
        with self._lock_for(version):
            if force:
                with self._guard:
                    self._lru.pop(version, None)
                    self._neg.pop(key, None)
            else:
                hit = self._cached(version, expected_sha)
                if hit:
                    return hit
            try:
                lm = self._load(version, expected_sha)
            except ServiceError as e:
                self._neg[key] = (self.clock() + self.negative_ttl, e)
                raise
            with self._guard:
                self._lru[version] = lm
                self._lru.move_to_end(version)
                while len(self._lru) > self.capacity:
                    self._lru.popitem(last=False)
            return lm

    def loaded_versions(self) -> dict:
        with self._guard:
            return {v: lm.sha256 for v, lm in self._lru.items()}

    def list(self) -> list:
        out = []
        loaded = self.loaded_versions()
        for d in sorted(self.root.iterdir()) if self.root.is_dir() else []:
            if not d.is_dir() or not VERSION_RE.match(d.name):
                continue
            e = {"version": d.name, "sha256": None, "featureSchemaVersion": None, "threshold": None,
                 "loaded": d.name in loaded, "verified": d.name in loaded}
            try:
                m = json.loads((d / "metadata.json").read_text(encoding="utf-8"))
                e.update(sha256=m["modelSha256"], featureSchemaVersion=m["featureSchemaVersion"], threshold=m["threshold"])
                if not (d / "model.joblib").exists():
                    e["problem"] = "model.joblib missing"
            except Exception:
                e["problem"] = "metadata unreadable"
            out.append(e)
        return out

    def readable(self) -> bool:
        return self.root.is_dir() and os.access(self.root, os.R_OK)

    # ------------------------------------------------------------ internals
    def _cached(self, version: str, expected_sha: str):
        with self._guard:
            lm = self._lru.get(version)
            if lm is None:
                return None
            if lm.sha256 != expected_sha:
                raise ServiceError("MODEL_HASH_MISMATCH", "expectedSha256 differs from the loaded artifact")
            self._lru.move_to_end(version)
            return lm

    def _lock_for(self, version: str) -> threading.Lock:
        with self._guard:
            return self._locks.setdefault(version, threading.Lock())

    def _load(self, version: str, expected_sha: str) -> LoadedModel:
        d = (self.root / version)
        if not (d / "model.joblib").is_file() or not (d / "metadata.json").is_file():
            raise ServiceError("MODEL_NOT_FOUND", f"{version} is not in the model store")
        blob = (d / "model.joblib").read_bytes()  # hash and load the same bytes (no TOCTOU)
        sha = hashlib.sha256(blob).hexdigest()
        if sha != expected_sha:
            raise ServiceError("MODEL_HASH_MISMATCH", "artifact hash differs from expectedSha256")
        try:
            meta = json.loads((d / "metadata.json").read_text(encoding="utf-8"))
            declared = meta["modelSha256"]
        except Exception:
            raise ServiceError("MODEL_INCOMPATIBLE", "metadata.json unreadable") from None
        if declared != sha:
            raise ServiceError("MODEL_HASH_MISMATCH", "artifact hash differs from metadata.modelSha256")
        self._compat(version, meta)
        try:
            payload = joblib.load(io.BytesIO(blob))
            model = ScoringModel(payload)
            if model.kind != meta["modelType"]:
                raise ValueError("kind mismatch")
        except ServiceError:
            raise
        except Exception:
            raise ServiceError("MODEL_LOAD_FAILED", "artifact could not be loaded") from None
        return LoadedModel(version, sha, meta, model)

    @staticmethod
    def _compat(version: str, meta: dict) -> None:
        try:
            libs = meta["libraries"]
            ok = (meta["artifactFormat"] == "sgm-1" and meta["modelVersion"] == version
                  and meta["featureSchemaVersion"] == FEATURE_SCHEMA_VERSION
                  and list(meta["featureNames"]) == list(FEATURE_NAMES)
                  and _mm(libs["scikit-learn"]) == _mm(sklearn.__version__) and _mm(libs["numpy"]) == _mm(np.__version__)
                  and 0 < float(meta["threshold"]) < 1)
        except Exception:
            raise ServiceError("MODEL_INCOMPATIBLE", "metadata incomplete or unreadable") from None
        if not ok:
            raise ServiceError("MODEL_INCOMPATIBLE", "feature schema, feature names, library versions or format differ")
