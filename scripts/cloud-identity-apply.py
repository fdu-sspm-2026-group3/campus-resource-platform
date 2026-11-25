#!/usr/bin/env python3
"""Explicit test-only application of current credentials to the running cloud stack."""
import os
import sys
from cloud_identity_apply import apply
from identity_secret_files import Failure


def main():
    try:
        if os.getenv("CLOUD") != "1" or os.getenv("ENV") != "test":
            raise Failure("CLOUD_IDENTITY_TEST_ONLY")
        apply(os.getenv("IDENTITY_SERVICE"), os.getenv("CLOUD_APPLY_COMMIT"),
              os.getenv("CLOUD_STATE_DIR") or "/var/lib/csp",
              os.getenv("IDENTITY_TOKEN_ENV_FILE"), os.getenv("CLOUD_ENV_FILE"))
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        return 75 if str(failure) == "CLOUD_DEPLOYMENT_BUSY" else 1
    except (OSError, ValueError, TypeError, KeyError, IndexError):
        print("CLOUD_IDENTITY_INVALID_RUNTIME", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
