"""Service error type; mapping per 08 section 5.3.1 / 10 section 5.1."""
STATUS = {
    "INVALID_BUNDLE": 422, "INSUFFICIENT_HISTORY": 422, "MODEL_NOT_FOUND": 404, "MODEL_HASH_MISMATCH": 409,
    "MODEL_INCOMPATIBLE": 409, "MODEL_LOAD_FAILED": 503, "OVERLOADED": 503, "INTERNAL_ERROR": 500,
    "UNAUTHORIZED": 401,
}


class ServiceError(Exception):
    def __init__(self, code: str, detail: str = "", status: int | None = None):
        super().__init__(code)
        self.code, self.detail, self.status = code, detail, status or STATUS[code]
