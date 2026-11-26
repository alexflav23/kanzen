#!/usr/bin/env python3
"""Machine-checkable specification, decision-register, and schema traceability audit.

Implements Milestone 1 verification for Issues #5 and #38:
  1. Every specs/F*.md and specs/W*.md file appears in specs/00-implementation-checkpoint.md's
     traceability matrix, with matching dated status banner and valid code/test paths.
  2. Every §12 / Open questions / Open decisions / Open items section in specs/*.md
     (excluding _template.md) links every item to DEC-NNN or #<issue>, with zero
     unowned TBD / TODO markers or unlinked Deferred / Remaining lines.
  3. Every DEC-NNN reference resolves to an entry in specs/03-decision-register.md
     (with valid status & non-goal triggers), and every #<N> issue reference is in 1..39.
  4. Every live table created across Flyway migrations (V1_0_0 .. V4_13_0) plus required
     core tables/aliases appears in specs/01-data-model.md.
  5. Exits 0 with a clear summary when zero warnings/orphans exist, and 1 otherwise.
"""

from __future__ import annotations

import glob
import os
import re
import sys
from pathlib import Path
from typing import Dict, List, Set, Tuple

ROOT = Path(__file__).resolve().parent.parent

CHECKPOINT_PATH = ROOT / "specs" / "00-implementation-checkpoint.md"
MASTER_PLAN_PATH = ROOT / "specs" / "00-master-implementation-plan.md"
DATA_MODEL_PATH = ROOT / "specs" / "01-data-model.md"
DECISION_REG_PATH = ROOT / "specs" / "03-decision-register.md"
MIGRATIONS_DIR = ROOT / "backend" / "src" / "main" / "resources" / "db" / "migration"

ROOT_DOC_FILES = [
    ROOT / "README.md",
    ROOT / "BUILD.md",
    ROOT / "CLAUDE.md",
    ROOT / "DEPLOY.md",
    ROOT / "SETUP.md",
    ROOT / "Kanzen-Platform-Spec.md",
    ROOT / "terraform" / "kanzen" / "README.md",
    ROOT / "mobile" / "README.md",
]

REQUIRED_CORE_TABLES = [
    "tenants",
    "tenant_setup",
    "tenant_preferences",
    "workspace_integrations",
    "workspace_calendar_map",
    "outbound_emails",
    "calendar_sync_queue",
    "calendar_sync_outbox",
    "gmail_send_queue",
    "notifications",
    "notification_deliveries",
    "gl_accounts",
    "gl_transactions",
    "gl_splits",
    "ledger_accounts",
    "ledger_posting_groups",
    "ledger_postings",
    "permission_sets",
    "permission_set_grants",
    "permission_rules",
    "role_sets",
    "teams",
    "entity_documents",
    "event_outbox",
]

VALID_ISSUE_RANGE = set(range(1, 40))


def strip_inline_code(line: str) -> str:
    """Remove inline backtick spans so meta-prose like `TBD` does not false-positive."""
    return re.sub(r"`[^`]*`", "", line)


def expand_brace_path(expr: str) -> List[str]:
    """Expand single-level brace globs like a/b/{c.scala,d/e.scala} into repo-relative paths."""
    expr = expr.strip().strip("`")
    match = re.search(r"\{([^{}]+)\}", expr)
    if not match:
        return [expr]
    prefix = expr[: match.start()]
    suffix = expr[match.end() :]
    expanded: List[str] = []
    for part in match.group(1).split(","):
        expanded.extend(expand_brace_path(prefix + part.strip() + suffix))
    return expanded


def extract_issue_numbers(text: str) -> List[int]:
    """Extract GitHub issue numbers from #N and /issues/N references (ignoring hex colours)."""
    nums: List[int] = []
    for m in re.finditer(r"https://github\.com/[^/\s]+/[^/\s]+/issues/(\d+)", text):
        nums.append(int(m.group(1)))
    # Match standalone #N (not preceded by word/hex/&/slash and not followed by hex letters like #AB1234)
    for m in re.finditer(r"(?<![A-Za-z0-9_&/])#(\d+)\b(?![A-Fa-f])", text):
        nums.append(int(m.group(1)))
    return nums


def parse_decision_register(errors: List[str]) -> Set[str]:
    if not DECISION_REG_PATH.exists():
        errors.append(f"Missing decision register: {DECISION_REG_PATH}")
        return set()

    content = DECISION_REG_PATH.read_text(encoding="utf-8")
    defined_decs: Set[str] = set()
    status_re = re.compile(
        r"^`\d{4}-\d{2}-\d{2} — (Decided & Implemented|Decided — Scheduled in #(\d+)|Explicit Non-Goal)`$"
    )

    for lineno, line in enumerate(content.splitlines(), 1):
        if not line.startswith("| `DEC-"):
            continue
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if len(cells) != 8:
            errors.append(
                f"specs/03-decision-register.md:{lineno}: expected 8 columns, got {len(cells)}"
            )
            continue
        dec_cell, spec_cell, question, owner, dated_status, disposition, rationale, trigger = cells
        m = re.fullmatch(r"`(DEC-\d{3})`", dec_cell)
        if not m:
            errors.append(
                f"specs/03-decision-register.md:{lineno}: malformed decision ID {dec_cell}"
            )
            continue
        dec_id = m.group(1)
        if dec_id in defined_decs:
            errors.append(f"specs/03-decision-register.md:{lineno}: duplicate {dec_id}")
        defined_decs.add(dec_id)

        if not spec_cell or not question or not owner or not disposition or not rationale:
            errors.append(
                f"specs/03-decision-register.md:{lineno}: {dec_id} has an empty required column"
            )
        sm = status_re.match(dated_status)
        if not sm:
            errors.append(
                f"specs/03-decision-register.md:{lineno}: {dec_id} invalid Dated Status: {dated_status}"
            )
        else:
            if sm.group(2):
                issue_num = int(sm.group(2))
                if issue_num not in VALID_ISSUE_RANGE:
                    errors.append(
                        f"specs/03-decision-register.md:{lineno}: {dec_id} scheduled issue #{issue_num} outside 1..39"
                    )
            if sm.group(1) == "Explicit Non-Goal" and trigger in ("", "—", "-"):
                errors.append(
                    f"specs/03-decision-register.md:{lineno}: {dec_id} is Explicit Non-Goal but lacks a Reconsideration Trigger"
                )

    if not defined_decs:
        errors.append("specs/03-decision-register.md: zero DEC-NNN rows found")
    return defined_decs


def check_traceability_matrix(
    fw_files: List[Path], defined_decs: Set[str], errors: List[str]
) -> Dict[str, str]:
    if not CHECKPOINT_PATH.exists():
        errors.append(f"Missing implementation checkpoint: {CHECKPOINT_PATH}")
        return {}

    content = CHECKPOINT_PATH.read_text(encoding="utf-8")
    matrix_status_by_spec: Dict[str, str] = {}

    row_re = re.compile(r"^\|\s*\[`([^`]+\.md)`\]\(([^)]+)\)\s*\|(.*)$")
    for lineno, line in enumerate(content.splitlines(), 1):
        m = row_re.match(line.strip())
        if not m:
            continue
        spec_name, link_target, rest = m.group(1), m.group(2), m.group(3)
        if link_target != spec_name:
            errors.append(
                f"specs/00-implementation-checkpoint.md:{lineno}: link target '{link_target}' != '{spec_name}'"
            )
        cols = [c.strip() for c in rest.strip().rstrip("|").split("|")]
        if len(cols) != 5:
            errors.append(
                f"specs/00-implementation-checkpoint.md:{lineno}: {spec_name} expected 6 total columns, got {len(cols) + 1}"
            )
            continue
        status_col, ac_col, code_col, test_col, dec_issue_col = cols
        clean_status = status_col.strip("*").strip()
        if spec_name in matrix_status_by_spec:
            errors.append(
                f"specs/00-implementation-checkpoint.md:{lineno}: duplicate matrix row for {spec_name}"
            )
        matrix_status_by_spec[spec_name] = clean_status

        for label, val in [
            ("Status", clean_status),
            ("Acceptance scenarios", ac_col),
            ("Implemented code paths", code_col),
            ("Automated tests", test_col),
            ("Decisions & tracked issues", dec_issue_col),
        ]:
            if not val:
                errors.append(
                    f"specs/00-implementation-checkpoint.md:{lineno}: {spec_name} has empty '{label}' cell"
                )

        if not re.search(r"(DEC-\d{3}|#\d+)", dec_issue_col):
            errors.append(
                f"specs/00-implementation-checkpoint.md:{lineno}: {spec_name} lacks DEC-NNN or #issue in last column"
            )

        # Verify every backtick-quoted path in code_col and test_col exists in the repo
        for col_label, col_text in [("code path", code_col), ("test path", test_col)]:
            spans = re.findall(r"`([^`]+)`", col_text)
            if not spans:
                errors.append(
                    f"specs/00-implementation-checkpoint.md:{lineno}: {spec_name} lists no backticked {col_label}s"
                )
            for span in spans:
                for rel_path in expand_brace_path(span):
                    target = ROOT / rel_path
                    if not target.exists():
                        errors.append(
                            f"specs/00-implementation-checkpoint.md:{lineno}: {spec_name} {col_label} does not exist: {rel_path}"
                        )

    expected_names = {p.name for p in fw_files}
    missing = sorted(expected_names - set(matrix_status_by_spec.keys()))
    extra = sorted(set(matrix_status_by_spec.keys()) - expected_names)
    for name in missing:
        errors.append(
            f"specs/00-implementation-checkpoint.md: spec file missing from traceability matrix: {name}"
        )
    for name in extra:
        errors.append(
            f"specs/00-implementation-checkpoint.md: unknown spec file in traceability matrix: {name}"
        )

    return matrix_status_by_spec


def check_specs_and_docs(
    fw_files: List[Path],
    matrix_status_by_spec: Dict[str, str],
    defined_decs: Set[str],
    errors: List[str],
) -> Tuple[int, Set[str], Set[int]]:
    all_spec_md = sorted(
        p for p in (ROOT / "specs").glob("*.md") if p.name != "_template.md"
    )
    fw_set = {p.resolve() for p in fw_files}
    strict_deferral_files = fw_set | {
        CHECKPOINT_PATH.resolve(),
        MASTER_PLAN_PATH.resolve(),
        DATA_MODEL_PATH.resolve(),
        DECISION_REG_PATH.resolve(),
        (ROOT / "specs" / "README.md").resolve(),
    }

    open_item_count = 0
    referenced_decs: Set[str] = set()
    referenced_issues: Set[int] = set()

    open_heading_re = re.compile(
        r"^#{1,3}\s+(?:12\.\s+Open\b|.*\bOpen\s+(?:questions|decisions|items)\b)",
        re.IGNORECASE,
    )
    any_heading_re = re.compile(r"^#{1,3}\s+")
    banner_re = re.compile(
        r"^>\s*\*\*Implementation checkpoint \(2026-11-26\):\s*([^.*]+)\.\*\*",
        re.MULTILINE,
    )

    for doc in all_spec_md + ROOT_DOC_FILES:
        if not doc.exists():
            errors.append(f"Missing expected documentation file: {doc.relative_to(ROOT)}")
            continue
        rel = doc.relative_to(ROOT)
        text = doc.read_text(encoding="utf-8")
        lines = text.splitlines()

        # Collect DEC and #issue references and validate ranges
        for m in re.finditer(r"\b(DEC-\d{3})\b", text):
            dec = m.group(1)
            referenced_decs.add(dec)
            if dec not in defined_decs:
                errors.append(
                    f"{rel}: references undefined decision '{dec}' (not in specs/03-decision-register.md)"
                )

        for num in extract_issue_numbers(text):
            referenced_issues.add(num)
            if num not in VALID_ISSUE_RANGE:
                errors.append(f"{rel}: references GitHub issue #{num} outside valid range 1..39")

        # Check dated checkpoint banner & open-questions presence on every F*/W* spec
        if doc.resolve() in fw_set:
            bm = banner_re.search(text)
            if not bm:
                errors.append(
                    f"{rel}: missing '> **Implementation checkpoint (2026-11-26): <Status>.**' banner"
                )
            else:
                banner_status = bm.group(1).strip()
                expected_status = matrix_status_by_spec.get(doc.name)
                if expected_status and banner_status.lower() != expected_status.lower():
                    errors.append(
                        f"{rel}: checkpoint banner status '{banner_status}' disagrees with matrix status '{expected_status}'"
                    )

        in_code_fence = False
        in_open_section = False
        found_open_section = False
        section_items = 0

        for idx, line in enumerate(lines, 1):
            stripped = line.strip()
            if stripped.startswith("```"):
                in_code_fence = not in_code_fence
                continue
            if in_code_fence:
                continue

            if open_heading_re.match(stripped):
                in_open_section = True
                found_open_section = True
                continue
            if in_open_section and any_heading_re.match(stripped):
                in_open_section = False

            # Check items inside Open questions / Open decisions / Open items sections
            if in_open_section and stripped:
                if re.match(r"^(\d+\.|[-*])\s+", stripped):
                    section_items += 1
                    open_item_count += 1
                    if not re.search(r"(DEC-\d{3}|#\d+)", stripped):
                        errors.append(
                            f"{rel}:{idx}: open question/item lacks DEC-NNN or #issue link: {stripped[:110]}"
                        )

            # Check for unowned TBD / TODO outside inline backtick spans
            prose = strip_inline_code(line)
            if re.search(r"\b(TBD|TODO)\b", prose):
                errors.append(f"{rel}:{idx}: unowned TBD/TODO marker: {stripped[:110]}")

            # Check for unlinked Deferred: / Remaining: / unchecked '- [ ]' items in strict spec files
            if doc.resolve() in strict_deferral_files:
                is_unchecked = bool(re.match(r"^\s*-\s*\[\s\]\s+", line))
                is_deferral_label = bool(
                    re.search(
                        r"(?:\*\*|\b)(?:Deferred|Remaining)(?:\*\*|\s*(?:\([^)]*\))?\s*:)",
                        prose,
                    )
                )
                if (is_unchecked or is_deferral_label) and not re.search(
                    r"(DEC-\d{3}|#\d+)", line
                ):
                    errors.append(
                        f"{rel}:{idx}: unlinked deferral / remaining / unchecked item (needs DEC-NNN or #issue): {stripped[:110]}"
                    )

        if doc.resolve() in fw_set:
            if not found_open_section:
                errors.append(f"{rel}: missing Open questions / decisions section")
            elif section_items == 0:
                errors.append(f"{rel}: Open questions / decisions section has zero items")

    return open_item_count, referenced_decs, referenced_issues


def check_flyway_schema(errors: List[str]) -> Tuple[int, int]:
    if not DATA_MODEL_PATH.exists():
        errors.append(f"Missing data model doc: {DATA_MODEL_PATH}")
        return 0, 0
    if not MIGRATIONS_DIR.exists():
        errors.append(f"Missing Flyway migrations dir: {MIGRATIONS_DIR}")
        return 0, 0

    dm_text = DATA_MODEL_PATH.read_text(encoding="utf-8")
    migration_files = sorted(MIGRATIONS_DIR.glob("V*.sql"))
    created_tables: Set[str] = set()
    create_re = re.compile(
        r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([a-zA-Z_][a-zA-Z0-9_]*)",
        re.IGNORECASE,
    )

    for mig in migration_files:
        sql = mig.read_text(encoding="utf-8")
        for m in create_re.finditer(sql):
            created_tables.add(m.group(1).lower())

    for tbl in sorted(created_tables):
        if not re.search(rf"`{re.escape(tbl)}`", dm_text):
            errors.append(
                f"specs/01-data-model.md: missing live Flyway table `{tbl}`"
            )

    for core_tbl in REQUIRED_CORE_TABLES:
        if not re.search(rf"`{re.escape(core_tbl)}`", dm_text):
            errors.append(
                f"specs/01-data-model.md: missing required core table/alias `{core_tbl}`"
            )

    return len(migration_files), len(created_tables)


def main() -> int:
    errors: List[str] = []

    fw_files = sorted(
        list((ROOT / "specs").glob("F*.md")) + list((ROOT / "specs").glob("W*.md"))
    )
    if not fw_files:
        print("ERROR: No specs/F*.md or specs/W*.md files found.", file=sys.stderr)
        return 1

    defined_decs = parse_decision_register(errors)
    matrix_status_by_spec = check_traceability_matrix(fw_files, defined_decs, errors)
    open_items, referenced_decs, referenced_issues = check_specs_and_docs(
        fw_files, matrix_status_by_spec, defined_decs, errors
    )
    num_migrations, num_tables = check_flyway_schema(errors)

    # Check if any DEC in 03-decision-register.md is completely unreferenced outside the register itself
    other_refs: Set[str] = set()
    for p in list((ROOT / "specs").glob("*.md")) + ROOT_DOC_FILES:
        if p.exists() and p.resolve() != DECISION_REG_PATH.resolve():
            other_refs.update(
                re.findall(r"\bDEC-\d{3}\b", p.read_text(encoding="utf-8"))
            )
    unreferenced_decs = sorted(defined_decs - other_refs)
    for dec in unreferenced_decs:
        errors.append(
            f"specs/03-decision-register.md: {dec} is never referenced in any spec or doc"
        )

    if errors:
        print(
            f"Spec traceability check FAILED with {len(errors)} orphan/validation error(s):",
            file=sys.stderr,
        )
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print("Kanzen Spec & Schema Traceability Audit — PASSED (0 warnings, 0 orphans)")
    print(f"  - Feature & wave specs verified in matrix : {len(fw_files)}/{len(fw_files)}")
    print(f"  - Decision register entries validated     : {len(defined_decs)} (DEC-001..DEC-{len(defined_decs):03d})")
    print(f"  - Spec open-question items dispositioned  : {open_items} (100% linked to DEC/#issue)")
    print(f"  - Distinct GitHub issues referenced       : {len(referenced_issues)} (all within #1..#39)")
    print(f"  - Flyway migrations & live tables synced  : {num_migrations} migrations, {num_tables} tables in 01-data-model.md")
    return 0


if __name__ == "__main__":
    sys.exit(main())
