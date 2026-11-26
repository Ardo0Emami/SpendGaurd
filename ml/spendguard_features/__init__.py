"""Point-in-time feature library shared by training and the inference service (ADR-012)."""
from .schema import (  # noqa: F401
    CATEGORIES, FEATURE_NAMES, FEATURE_SCHEMA_VERSION, EVIDENCE_SCHEMA_VERSION, C,
)

__version__ = "1.0.0"
