"""The Python-to-Java settings contract, checked without a phone.

plugin.py talks to the dex by reflection: invoke_hook() picks a PlayerHook method by name and
parameter count and answers None - silently - when there is none. Nothing at build time notices
a setter renamed on the Java side or a default that went missing, so the feature simply dies on
the phone. This reads both sides as text (plugin.py is never imported - it needs the Android
host) and refuses three mismatches:

  1. a SETTING_SETTERS key with no SETTING_DEFAULTS entry - on_setting_changed would raise
     KeyError inside its try/except and drop the push;
  2. a setter name in SETTING_SETTERS that is not a public static method of PlayerHook;
  3. a literal passed to self.push("...") or self.invoke_hook("...") that PlayerHook lacks.

Usage: python check_settings_contract.py [plugin.py] [java-source-dir]
Exit 0 and one "settings contract: OK" line when all three hold; exit 1 listing the mismatches.
"""
import ast
import io
import os
import re
import sys


def load_tables(tree):
    """SETTING_DEFAULTS as a set of keys, SETTING_SETTERS as {key: setter name}."""
    defaults = set()
    setters = {}
    for node in tree.body:
        if not isinstance(node, ast.Assign) or not isinstance(node.targets[0], ast.Name):
            continue
        name = node.targets[0].id
        if name == "SETTING_DEFAULTS" and isinstance(node.value, ast.Dict):
            defaults = {key.value for key in node.value.keys if isinstance(key, ast.Constant)}
        if name == "SETTING_SETTERS" and isinstance(node.value, ast.Dict):
            for key, value in zip(node.value.keys, node.value.values):
                if (isinstance(key, ast.Constant) and isinstance(value, ast.Tuple)
                        and value.elts and isinstance(value.elts[0], ast.Constant)):
                    setters[key.value] = value.elts[0].value
    return defaults, setters


def public_static_methods(java):
    pattern = re.compile(r"public\s+static\s+(?:final\s+)?[\w<>\[\], .?]+?\s+(\w+)\s*\(")
    return set(pattern.findall(java))


def hook_literals(source):
    return set(re.findall(r"\.(?:push|invoke_hook)\(\s*\"(\w+)\"", source))


def main(argv):
    here = os.path.dirname(os.path.abspath(__file__))
    plugin = argv[1] if len(argv) > 1 else os.path.join(here, "..", "plugin.py")
    java_dir = argv[2] if len(argv) > 2 else os.path.join(here, "..", "src", "crescendo", "player")
    with io.open(plugin, encoding="utf-8") as handle:
        source = handle.read()
    with io.open(os.path.join(java_dir, "PlayerHook.java"), encoding="utf-8") as handle:
        hook = handle.read()

    defaults, setters = load_tables(ast.parse(source))
    statics = public_static_methods(hook)
    problems = []
    for key in sorted(set(setters) - defaults):
        problems.append("SETTING_SETTERS[%r] names %r but has no SETTING_DEFAULTS entry"
                        % (key, setters[key]))
    for key in sorted(setters):
        if setters[key] not in statics:
            problems.append("SETTING_SETTERS[%r] names %r, which is not a public static PlayerHook method"
                            % (key, setters[key]))
    for name in sorted(hook_literals(source) - statics):
        problems.append('push/invoke_hook calls "%s", which is not a public static PlayerHook method' % name)

    if problems:
        for problem in problems:
            print("settings contract: " + problem)
        return 1
    print("settings contract: OK (%d setters, %d defaults, %d hook names)"
          % (len(setters), len(defaults), len(hook_literals(source))))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
