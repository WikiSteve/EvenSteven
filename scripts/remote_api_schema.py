#!/usr/bin/env python3
"""Stdlib-only JSON-Schema validator subset for the #489 remote-API schema.

Used by conformance test 1 (schema) for the remote-control lead: validates
documents against the definitions in docs/remote-api/api-schema.json
(PR #502, branch docs/issue489-ui-catalog).

This is intentionally NOT a full JSON-Schema implementation. It supports
exactly the keyword set actually used by api-schema.json (plus the
standard keywords listed in the task), and silently ignores unknown
keywords while collecting them in SchemaValidator.warnings so a missing
feature is visible instead of silently ignored.

Usage:
  python3 scripts/remote_api_schema.py SCHEMA DEF DOC.json
    SCHEMA  path to api-schema.json
    DEF     definition name inside that schema
    DOC.json  path to the document to validate

Prints one error per line ("<json-pointer-ish path>: <reason>") on stdout.
Exit 1 when any error was found, exit 0 when the document is valid,
exit 2 when arguments/files are unreadable.
"""

import argparse
import json
import re
import sys
import uuid

# Keywords treated as pure metadata and ignored silently (never validated,
# never reported as warnings).
_IGNORED_KEYWORDS = {
    "$schema", "$id", "$comment", "$defs", "definitions",
    "title", "description", "default", "examples", "example", "$defs",
}

# Known keywords this validator implements. Anything else (that is not in
# _IGNORED_KEYWORDS) is reported in SchemaValidator.warnings and ignored.
_SUPPORTED_KEYWORDS = {
    "type", "const", "enum", "required", "properties",
    "additionalProperties", "items", "anyOf", "oneOf", "allOf", "not",
    "format", "minimum", "maximum", "minLength", "maxLength", "pattern",
    "minItems", "maxItems", "propertyNames", "$ref",
}

_UUID_RE = re.compile(
    r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-"
    r"[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)


def load_schema(path):
    """Load the schema file at *path* and return it as a dict."""
    with open(path, "r", encoding="utf-8") as fh:
        schema = json.load(fh)
    if not isinstance(schema, dict):
        raise ValueError("schema must be a JSON object: " + str(path))
    return schema


def _pointer_escape(segment):
    """Escape a path segment for JSON-pointer-ish display."""
    if isinstance(segment, bool):
        return "true" if segment else "false"
    if isinstance(segment, (int, float)):
        return str(segment)
    if segment is None:
        return "null"
    return str(segment).replace("~", "~0").replace("/", "~1")


def _json_equal(a, b):
    """JSON semantics equality: booleans are not numbers, etc."""
    if isinstance(a, bool) or isinstance(b, bool):
        return type(a) is type(b) and a == b
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return a == b
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(_json_equal(x, y) for x, y in zip(a, b))
    if isinstance(a, dict) and isinstance(b, dict):
        return set(a) == set(b) and all(_json_equal(a[k], b[k]) for k in a)
    return a == b


def _type_matches(value, type_name):
    if type_name == "null":
        return value is None
    if type_name == "boolean":
        return isinstance(value, bool)
    if type_name == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if type_name == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    if type_name == "string":
        return isinstance(value, str)
    if type_name == "array":
        return isinstance(value, list)
    if type_name == "object":
        return isinstance(value, dict)
    return False


class SchemaValidator(object):
    """Validate a JSON document against one definition of a schema.

    Usage:
        validator = SchemaValidator(schema_dict)
        errors = validator.validate(doc, "wireResponse")
        warnings = validator.warnings  # unknown keywords seen in schema
    """

    def __init__(self, schema):
        if not isinstance(schema, dict):
            raise ValueError("schema must be a dict")
        self.schema = schema
        self.warnings = []
        self._warned = set()

    # -- public API ----------------------------------------------------

    def validate(self, doc, definition_name):
        """Validate *doc* against the named definition.

        Returns a list of error strings (empty when valid). Every error
        is "<json-pointer-ish path>: <reason>". Paths are root-relative;
        "/" is the document itself.
        """
        defs = self.schema.get("definitions")
        if not isinstance(defs, dict):
            raise ValueError("schema has no 'definitions' object")
        if definition_name not in defs:
            raise KeyError("unknown definition: " + str(definition_name))
        target = defs[definition_name]
        if not isinstance(target, dict):
            raise ValueError("definition must be an object: " + definition_name)
        self.warnings = []
        self._warned = set()
        return self._validate(doc, target, "")

    # -- internals ----------------------------------------------------

    def _warn_once(self, key, message):
        if key not in self._warned:
            self._warned.add(key)
            self.warnings.append(message)

    def _collect_warnings(self, node, path):
        for key in node.keys():
            if key in _IGNORED_KEYWORDS or key in _SUPPORTED_KEYWORDS:
                continue
            self._warn_once("unknown:" + key,
                            "unknown keyword %r ignored (at %s)" % (key, path))

    def _resolve_ref(self, node, ref, path):
        """Resolve a local $ref of the form #/definitions/X."""
        match = re.match(r"^#/definitions/([^/]+)$", str(ref))
        if not match:
            self._warn_once("$ref:" + str(ref),
                            "unsupported $ref %r ignored (at %s)" % (ref, path))
            return None
        defs = self.schema.get("definitions", {})
        name = match.group(1)
        target = defs.get(name)
        if target is None:
            self._warn_once("unresolved:" + str(ref),
                            "unresolved $ref %r at %s" % (ref, path))
            # Unknown ref target: fail closed, not silently valid.
            return {"_broken": True, "_ref": ref}
        return target

    def _validate(self, value, schema, path):
        def emit(reason):
            return (path if path else "/") + ": " + reason

        if schema is True:
            return []
        if schema is False:
            # Schema "false": must never match.
            return [emit("document does not match the schema")]
        if not isinstance(schema, dict):
            self.warnings.append("invalid schema node at %s (ignored)" % (path or "/"))
            return []

        self._collect_warnings(schema, path or "/")

        errors = []

        # 1) $ref resolution (sibling keywords still apply).
        ref = schema.get("$ref")
        if ref is not None:
            resolved = self._resolve_ref(schema, ref, path or "/")
            if resolved is not None and not resolved.get("_broken"):
                errors.extend(self._validate(value, resolved, path))
            elif resolved is not None and resolved.get("_broken"):
                errors.append(emit("unresolved $ref %r" % ref))
            # When resolved is None (unsupported $ref) the sibling
            # keywords on the original schema still apply below.

        # 2) const
        if "const" in schema:
            if not _json_equal(value, schema["const"]):
                errors.append(emit("must equal const %s (got %s)" %
                                        (json.dumps(schema["const"], sort_keys=True), _short(value))))

        # 3) type
        if "type" in schema:
            types = schema["type"]
            if isinstance(types, str):
                types = [types]
            if not isinstance(types, list):
                self.warnings.append("invalid 'type' at %s (ignored)" % (path or "/"))
                types = None
            if types is not None:
                if not any(_type_matches(value, t) for t in types):
                    errors.append(emit("expected type %s (got %s)" %
                                        (" or ".join(types), _json_type_name(value))))

        # 4) enum
        if "enum" in schema:
            enum = schema["enum"]
            if isinstance(enum, list) and not any(_json_equal(value, item) for item in enum):
                shown = ", ".join(json.dumps(v, sort_keys=True) for v in enum)
                errors.append(emit("must be one of [%s] (got %s)" % (shown, _short(value))))

        # 5) pattern (strings only; ignored otherwise, per JSON Schema)
        if "pattern" in schema and isinstance(value, str):
            try:
                if not re.search(schema["pattern"], value):
                    errors.append(emit("string must match pattern '%s'" % schema["pattern"]))
            except re.error as exc:
                self.warnings.append("invalid pattern %r at %s (ignored): %s" %
                                     (schema["pattern"], path or "/", exc))

        # 6) minimum / maximum (numbers only)
        if "minimum" in schema and _is_number(value):
            if value < schema["minimum"]:
                errors.append(emit("must be >= %s (got %s)" % (schema["minimum"], value)))
        if "maximum" in schema and _is_number(value):
            if value > schema["maximum"]:
                errors.append(emit("must be <= %s (got %s)" % (schema["maximum"], value)))

        # 7) minLength / maxLength (strings only)
        if isinstance(value, str):
            if "minLength" in schema and len(value) < schema["minLength"]:
                errors.append(emit("string too short (%d < %d)" %
                                   (len(value), schema["minLength"])))
            if "maxLength" in schema and len(value) > schema["maxLength"]:
                errors.append(emit("string too long (%d > %d)" %
                                   (len(value), schema["maxLength"])))

        # 8) minItems / maxItems (arrays only)
        if isinstance(value, list):
            if "minItems" in schema and len(value) < schema["minItems"]:
                errors.append(emit("array too short (%d < %d)" %
                                   (len(value), schema["minItems"])))
            if "maxItems" in schema and len(value) > schema["maxItems"]:
                errors.append(emit("array too long (%d > %d)" %
                                   (len(value), schema["maxItems"])))

        # 9) format (strings only)
        if "format" in schema and isinstance(value, str):
            fmt = schema["format"]
            if fmt == "uuid":
                if not _valid_uuid(value):
                    errors.append(emit("string must be a valid uuid (got %s)" % _short(value)))
            else:
                # Unknown formats are flagged (not silently accepted),
                # but only when they are actually used in the schema.
                errors.append(emit("unsupported format %r in schema" % fmt))

        # 10) object-specific keywords
        if isinstance(value, dict):
            # required
            for key in (schema.get("required") or []):
                if key not in value:
                    errors.append(emit("missing required property %r" % key))

            properties = schema.get("properties") or {}
            if isinstance(properties, dict):
                for key, subschema in properties.items():
                    if key in value:
                        errors.extend(self._validate(value[key], subschema,
                                                     path + "/" + _pointer_escape(key)))

            if "propertyNames" in schema:
                prop_names_schema = schema["propertyNames"]
                for key in value.keys():
                    errors.extend(self._validate(key, prop_names_schema,
                                                 path + "/propertyNames/" + _pointer_escape(key)))

            additional_props = schema.get("additionalProperties", True)
            if additional_props is False:
                known = set(properties) if isinstance(properties, dict) else set()
                for key in value.keys():
                    if key not in known:
                        errors.append((path + "/" + _pointer_escape(key))
                                       + ": additional property %r not allowed" % key)
            elif additional_props is not True and additional_props is not None:
                known = set(properties) if isinstance(properties, dict) else set()
                for key in value.keys():
                    if key not in known:
                        errors.extend(self._validate(value[key], additional_props,
                                                     path + "/" + _pointer_escape(key)))

        # 11) array-specific keywords
        if isinstance(value, list) and "items" in schema:
            items = schema["items"]
            if isinstance(items, list):
                # Tuple typing (best effort): position i against items[i].
                for i, item in enumerate(value):
                    if i < len(items):
                        errors.extend(self._validate(item, items[i], path + "/" + str(i)))
            else:
                for i, item in enumerate(value):
                    errors.extend(self._validate(item, items, path + "/" + str(i)))

        # 12) combinators
        if "allOf" in schema and isinstance(schema["allOf"], list):
            for branch in schema["allOf"]:
                errors.extend(self._validate(value, branch, path))

        if "anyOf" in schema and isinstance(schema["anyOf"], list):
            branch_errors = [self._validate(value, branch, path) for branch in schema["anyOf"]]
            if not any(not b for b in branch_errors):
                # No branch matched: report one error per failing branch.
                for i, b in enumerate(branch_errors):
                    detail = b[0].split(": ", 1)[-1] if b else "no error"
                    errors.append(emit("anyOf: no branch matched (branch %d: %s)" % (i, detail)))

        if "oneOf" in schema and isinstance(schema["oneOf"], list):
            branch_errors = [self._validate(value, branch, path) for branch in schema["oneOf"]]
            passing = sum(1 for b in branch_errors if not b)
            if passing != 1:
                errors.append(emit("oneOf: expected exactly one branch to match (%d did)" % passing))

        if "not" in schema:
            not_errors = self._validate(value, schema["not"], path)
            if not not_errors:
                errors.append(emit("must not match the 'not' schema"))

        return errors

def _is_number(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def _json_type_name(v):
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "boolean"
    if isinstance(v, int):
        return "integer"
    if isinstance(v, float):
        return "number"
    if isinstance(v, str):
        return "string"
    if isinstance(v, list):
        return "array"
    if isinstance(v, dict):
        return "object"
    return type(v).__name__


def _short(value, limit=80):
    try:
        text = json.dumps(value, sort_keys=True, default=str)
    except Exception:
        text = str(value)
    if len(text) > limit:
        text = text[: limit - 3] + "..."
    return text


def _valid_uuid(value):
    if not isinstance(value, str):
        return False
    if not _UUID_RE.match(value):
        return False
    try:
        uuid.UUID(value)
        return True
    except ValueError:
        return False


def _main(argv=None):
    parser = argparse.ArgumentParser(
        description="Validate a JSON document against one definition in an api-schema.json."
    )
    parser.add_argument("schema", help="path to api-schema.json")
    parser.add_argument("definition", help="definition name inside the schema")
    parser.add_argument("doc", help="path to the document to validate")
    args = parser.parse_args(argv)

    try:
        schema = load_schema(args.schema)
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        print("error: cannot load schema %s: %s" % (args.schema, exc), file=sys.stderr)
        return 2

    try:
        with open(args.doc, "r", encoding="utf-8") as fh:
            doc = json.load(fh)
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        print("error: cannot load document %s: %s" % (args.doc, exc), file=sys.stderr)
        return 2

    validator = SchemaValidator(schema)
    try:
        errors = validator.validate(doc, args.definition)
    except KeyError:
        print("error: unknown definition: %s" % args.definition, file=sys.stderr)
        return 2
    except ValueError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 2

    for warning in validator.warnings:
        print("warning: " + warning, file=sys.stderr)

    if errors:
        for error in errors:
            print(error)
        print("FAIL: %d error(s)" % len(errors))
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(_main())
