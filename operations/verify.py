import hashlib
import json
from pathlib import Path
import subprocess
import sys
import urllib.request

root = Path(__file__).resolve().parent
output = Path(sys.argv[1]).resolve()
output.mkdir(parents=True, exist_ok=True)
jar = output / "tla2tools.jar"
digest = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
if not jar.exists():
    with urllib.request.urlopen("https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar", timeout=90) as response:
        data = response.read()
    if hashlib.sha256(data).hexdigest() != digest:
        sys.exit("Unexpected TLC download")
    jar.write_bytes(data)
if hashlib.sha256(jar.read_bytes()).hexdigest() != digest:
    sys.exit("Unexpected TLC checksum")

plan = json.loads((root / "import.json").read_text())
steps = [step for phase in plan.values() for step in phase]
if list(plan) != ["Prepare", "Execute", "Commit", "Finalize"] or not all(plan.values()):
    sys.exit("All four phases must be present in order")
expected = {"Prepare": ["inspect"], "Execute": ["copy", "sync", "verify"],
            "Commit": ["publish"], "Finalize": ["finish"]}
for phase, actions in plan.items():
    if sorted(actions) != expected[phase]:
        sys.exit(f"Missing, repeated or misplaced action in {phase}")

def check(actions, negative=False, module="Import"):
    sequence = "<<" + ", ".join(map(json.dumps, actions)) + ">>"
    model = (root / f"{module}.tla").read_text()
    if module == "Concurrent":
        model = model.replace("CONSTANT Plan, Guard", "CONSTANT Plan\nCONSTANT Guard")
        guard = "FALSE" if negative else "TRUE"
        config = f"CONSTANT Guard = {guard}\nSPECIFICATION Spec\nPROPERTY Resumes\n"
    else:
        config = "INIT Init\nNEXT Next\n"
    (output / f"{module}.tla").write_text(model.replace("CONSTANT Plan", "Plan == " + sequence))
    (output / f"{module}.cfg").write_text(config + "INVARIANT Safe\n")
    result = subprocess.run(["java", "-Djava.io.tmpdir=" + str(output), "-XX:+UseParallelGC", "-Xmx256m", "-cp", str(jar),
                             "tlc2.TLC", "-cleanup", "-workers", "1", module],
                            cwd=output, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if negative:
        if result.returncode == 0 or "Invariant Safe is violated" not in result.stdout:
            sys.exit("Expected counterexample for unsafe deletion\n" + result.stdout)
    else:
        print(result.stdout)
        if result.returncode or "Model checking completed. No error has been found" not in result.stdout:
            sys.exit("Import verification failed")

check(["finish"] + [s for s in steps if s != "finish"], negative=True)
check(steps)
check(steps, negative=True, module="Concurrent")
check(steps, module="Concurrent")
generated = output / "kotlin"
generated.mkdir(exist_ok=True)

def generate(plan, module, signature):
    lines = ["package dev.antite.operations", "", signature,
             f'    stages.step("{module}") {{']
    previous = ""
    for phase, actions in plan.items():
        lines.append(f"        val {phase.lower()}Result = stages.step(Phase.{phase}.name) {{")
        for action in actions:
            lines.append(f'            val {action}Result = stages.step("{action}") {{ {action}({previous}) }}')
            previous = action + "Result"
        lines.extend(["            " + previous, "        }"])
        previous = phase.lower() + "Result"
    lines.extend(["        " + previous, "    }", ""])
    (generated / f"{module}Plan.kt").write_text("\n".join(lines))

generate(plan, "Import", "internal fun <P, C, S, V, D, R> ImportActions<P, C, S, V, D, R>.runImport(stages: Stages): R =")
database = json.loads((root / "database.json").read_text())
if list(database) != list(plan) or list(database.values()) != [["open"], ["perform"], ["publish"], ["finish"]]:
    sys.exit("Invalid database phases")
check(["open", "publish", "perform", "finish"], negative=True, module="Database")
check([step for phase in database.values() for step in phase], module="Database")
generate(database, "Database", "internal fun <D, R> DatabaseActions<D, R>.runDatabasePlan(stages: Stages): R =")

tabs = json.loads((root / "tabs.json").read_text())
if list(tabs) != list(plan) or list(tabs.values()) != [["prepare"], ["stage"], ["publish"], ["cleanup"]]:
    sys.exit("Invalid tab phases")
check(["prepare", "publish", "stage", "cleanup"], negative=True, module="Tabs")
check([step for phase in tabs.values() for step in phase], module="Tabs")
generate(tabs, "Tabs", "fun <P, S, R> saveTabs(stages: Stages, prepare: () -> P, stage: (P) -> S, publish: (S) -> P, cleanup: (P) -> R): R =")
