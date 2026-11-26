import sys
from pathlib import Path

from . import generate as g

if len(sys.argv) > 1 and sys.argv[1] == "verify":
    ok = g.verify(Path(sys.argv[2]))
    print("OK" if ok else "MISMATCH")
    sys.exit(0 if ok else 1)
g.main(sys.argv[2:] if len(sys.argv) > 1 and sys.argv[1] == "generate" else None)
