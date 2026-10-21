"""REQ-X-013 / REQ-P-013: exercise the AWK programs used by both contract checks."""

from pathlib import Path
import re
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[2]


def parser_program(script, pattern):
    source = (ROOT / script).read_text()
    match = re.search(pattern, source, re.DOTALL)
    if match is None:
        raise AssertionError(f"Cannot locate the production AWK program in {script}")
    return match.group(1)


def operations(kind, yaml):
    # Run the actual production parser, rather than duplicating its path-matching logic.
    if kind == "static":
        program = parser_program(
            "scripts/check-contract.sh", r"extract_ops\(\).*?awk '(.*?)'\s+\"\$1\""
        )
    else:
        program = parser_program(
            "tests/e2e/contract-smoke.sh", r"ops=\"\$\(awk '(.*?)'\s+\"\$\{contract\}\""
        )
    result = subprocess.run(
        ["awk", program], input=yaml, text=True, capture_output=True, check=True
    )
    rows = [line.split() for line in result.stdout.splitlines()]
    if kind == "static":
        return {(row[1], row[0]) for row in rows}
    return {(row[0], row[1]) for row in rows}


class ContractPathsTest(unittest.TestCase):
    def assert_operations(self, yaml, expected):
        for kind in ("static", "smoke"):
            with self.subTest(parser=kind):
                self.assertEqual(operations(kind, yaml), expected)

    def test_req_x_013_plain_paths_keep_their_methods(self):
        self.assert_operations(
            """paths:
  /rooms:
    get:
      responses:
        '200':
          description: OK
    post:
      responses:
        '201':
          description: Created
  /rooms/{id}:
    get:
      responses:
        '404':
          description: Missing
""",
            {("GET", "/rooms"), ("POST", "/rooms"), ("GET", "/rooms/{id}")},
        )

    def test_req_x_013_action_paths_do_not_inherit_the_previous_path(self):
        self.assert_operations(
            """paths:
  /room-bookings/{id}:
    get:
      summary: Booking details
  /room-bookings/{id}:approve:
    post:
      summary: Approve
  /room-bookings/{id}:reject:
    post:
      summary: Reject
  /room-bookings/{id}:cancel:
    post:
      summary: Cancel
  /room-bookings/{id}/timeline:
    get:
      summary: Timeline
""",
            {
                ("GET", "/room-bookings/{id}"),
                ("POST", "/room-bookings/{id}:approve"),
                ("POST", "/room-bookings/{id}:reject"),
                ("POST", "/room-bookings/{id}:cancel"),
                ("GET", "/room-bookings/{id}/timeline"),
            },
        )

    def test_req_x_013_m2_contract_has_exactly_seven_operations(self):
        self.assert_operations(
            (ROOT / "contracts/m2-room.v1.yaml").read_text(),
            {
                ("POST", "/room-bookings"),
                ("GET", "/room-bookings"),
                ("GET", "/room-bookings/{id}"),
                ("POST", "/room-bookings/{id}:approve"),
                ("POST", "/room-bookings/{id}:reject"),
                ("POST", "/room-bookings/{id}:cancel"),
                ("GET", "/room-bookings/{id}/timeline"),
            },
        )

    def test_req_x_013_smoke_parser_keeps_404_metadata_per_operation(self):
        program = parser_program(
            "tests/e2e/contract-smoke.sh", r"ops=\"\$\(awk '(.*?)'\s+\"\$\{contract\}\""
        )
        result = subprocess.run(
            ["awk", program],
            input="""paths:
  /rooms/{id}:
    get:
      responses:
        '404':
          description: Missing
    post:
      responses:
        '200':
          description: OK
  /rooms:
    get:
      responses:
        '200':
          description: OK
""",
            text=True, capture_output=True, check=True,
        )
        self.assertEqual(
            set(result.stdout.splitlines()),
            {"GET /rooms/{id} 1", "POST /rooms/{id} 0", "GET /rooms 0"},
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
