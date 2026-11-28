"""Validation shared by task creation and rule replacement."""

from __future__ import annotations

from typing import Any


class RuleError(ValueError):
    pass


ALLOWED_ACTIONS = {"observe", "modify_args", "replace_result", "throw"}
ALLOWED_KINDS = {"java", "native", "jni_register"}
ALLOWED_PHASES = {"early", "class_loaded", "so_loaded", "runtime"}


def validate_rules(rules: list[dict[str, Any]]) -> None:
    if not isinstance(rules, list) or len(rules) > 256:
        raise RuleError("rules must be a list of at most 256 items")
    identifiers: set[str] = set()
    replacements: set[tuple[str, str]] = set()
    for rule in rules:
        if not isinstance(rule, dict):
            raise RuleError("each rule must be an object")
        rule_id = rule.get("ruleId")
        kind = rule.get("kind")
        action = rule.get("action", "observe")
        phase = rule.get("phase", "runtime")
        target = rule.get("target")
        if not isinstance(rule_id, str) or not rule_id or rule_id in identifiers:
            raise RuleError("ruleId must be unique and nonempty")
        identifiers.add(rule_id)
        if kind not in ALLOWED_KINDS or action not in ALLOWED_ACTIONS or phase not in ALLOWED_PHASES:
            raise RuleError(f"invalid kind, action or phase in {rule_id}")
        if not isinstance(target, dict):
            raise RuleError(f"target must be an object in {rule_id}")
        if kind == "java":
            if not all(isinstance(target.get(key), str) and target[key] for key in ("class", "method", "descriptor")):
                raise RuleError(f"Java class, method and descriptor are required in {rule_id}")
        elif kind == "native":
            if not isinstance(target.get("library"), str) or not target["library"]:
                raise RuleError(f"native library is required in {rule_id}")
            if not target.get("symbol") and not isinstance(target.get("offset"), int):
                raise RuleError(f"native symbol or offset is required in {rule_id}")
            if "offset" in target and not target.get("buildId"):
                raise RuleError(f"ELF offset requires buildId in {rule_id}")
            if target.get("signature") not in {"i32(i32)", "i32(i32,i32)", "i32(ptr)", "i32(ptr,ptr)"}:
                raise RuleError(f"unsupported native signature in {rule_id}")
            if action not in {"observe", "replace_result"}:
                raise RuleError(f"unsupported native action in {rule_id}")
        elif action != "observe":
            raise RuleError("JNI registration rules only support observation")
        if action != "observe":
            if "value" not in rule and action != "throw":
                raise RuleError(f"mock value is required in {rule_id}")
            location = (kind, str(sorted(target.items())))
            if location in replacements:
                raise RuleError(f"conflicting Mock rules at {location}")
            replacements.add(location)
