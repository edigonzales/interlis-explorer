"""Install and exercise the current INTERLIS plugin in a disposable macOS workspace."""

import argparse
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parents[2]
FIXTURE = ROOT / "testdata/reference/iox/ili24/relations-demo.xtf"
REPOSITORY = ROOT / "interlis-dbeaver/build/repository"
CONNECTION = "interlis-demo"


def prepare_workspace(workspace):
    project = workspace / "General"
    settings = project / ".dbeaver"
    settings.mkdir(parents=True)
    (project / ".project").write_text(
        "<projectDescription><name>General</name><natures>"
        "<nature>org.jkiss.dbeaver.DBeaverNature</nature>"
        "</natures></projectDescription>\n", encoding="utf-8"
    )
    (settings / "data-sources.json").write_text(json.dumps({
        "connections": {
            CONNECTION: {
                "provider": "guru.interlis.dbeaver.xtf",
                "driver": "interlis-xtf",
                "name": "INTERLIS demo",
                "read-only": True,
                "configuration": {
                    "database": str(FIXTURE),
                    "url": str(FIXTURE),
                    "configurationType": "MANUAL",
                    "provider-properties": {
                        "interlis.modelFiles": str(FIXTURE.with_name("RelationsDemo.ili")),
                    },
                },
            },
        },
    }), encoding="utf-8")


def wait_for(desktop, condition, description):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if desktop.poll() is not None:
            raise RuntimeError(f"DBeaver exited with code {desktop.returncode} while {description}.")
        if condition():
            return
        time.sleep(0.25)
    raise RuntimeError(f"Timed out while {description}.")


def smoke(target_app, test_dir):
    app = test_dir / "DBeaver.app"
    eclipse = app / "Contents/Eclipse"
    configuration = eclipse / "configuration"
    home = test_dir / "home"
    temp = test_dir / "tmp"
    workspace = test_dir / "workspace"
    home.mkdir()
    temp.mkdir()
    prepare_workspace(workspace)
    subprocess.run(["ditto", target_app, app], check=True, timeout=60)

    launcher, = (eclipse / "plugins").glob("org.eclipse.equinox.launcher_*.jar")
    vm_args = [f"-Duser.home={home}", f"-Djava.io.tmpdir={temp}"]
    with (test_dir / "install.log").open("wb") as output:
        subprocess.run([
            eclipse / "jre/Contents/Home/bin/java", *vm_args, "-jar", launcher,
            "-install", eclipse, "-configuration", configuration, "-data", "@none", "-nosplash",
            "-application", "org.eclipse.equinox.p2.director",
            "-repository", REPOSITORY.as_uri(),
            "-installIU", "guru.interlis.dbeaver.feature.feature.group",
        ], stdout=output, stderr=subprocess.STDOUT, check=True, timeout=60)

    command = [app / "Contents/MacOS/dbeaver", "-configuration", configuration,
               "-data", workspace]
    desktop_vm = ["--launcher.appendVmargs", "-vmargs", *vm_args,
                  "-Dproduct.config.disable=true", "-Ddbeaver.debug.skip-version-check=true"]
    log = test_dir / "desktop.log"
    with log.open("wb") as output, (test_dir / "commands.log").open("wb") as commands:
        def rpc(*args):
            subprocess.run([*command, *args, *desktop_vm], stdout=commands,
                           stderr=subprocess.STDOUT, check=True, timeout=20)

        desktop = subprocess.Popen(
            [*command, "-user", home, "-nosplash", "-consoleLog", *desktop_vm],
            stdout=output, stderr=subprocess.STDOUT
        )
        try:
            wait_for(desktop, lambda: "Finish initialization" in log.read_text(errors="replace"),
                     "starting the isolated workspace")
            rpc("-con", CONNECTION)
            store_pattern = "interlis-explorer-*/transfer.duckdb"

            def connected():
                message = f"Connected to a datasource: id='{CONNECTION}', databaseProductName='INTERLIS'"
                return message in log.read_text(errors="replace") and any(temp.glob(store_pattern))

            wait_for(desktop, connected, "importing RelationsDemo into DuckDB")
            rpc("-disconnectAll")
            wait_for(desktop, lambda: not any(temp.glob("interlis-explorer-*")),
                     "removing the DuckDB store after disconnect")
            rpc("-stop")
            desktop.wait(timeout=20)
        finally:
            if desktop.poll() is None:
                desktop.terminate()
                try:
                    desktop.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    desktop.kill()
                    desktop.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target_app", type=Path, help="fresh DBeaver CE 26.2.4 .app with its bundled Java 25")
    args = parser.parse_args()
    if sys.platform != "darwin":
        parser.error("the desktop smoke test requires macOS")
    target_app = args.target_app.resolve()
    target = target_app / "Contents/Eclipse"
    if not (target / "jre/Contents/Home/bin/java").is_file():
        parser.error("the DBeaver app must contain its bundled Java runtime")

    subprocess.run([ROOT / "gradlew", f"-PdbeaverHome={target}", ":interlis-dbeaver:p2Repository"],
                   cwd=ROOT, check=True)
    build = ROOT / "build"
    build.mkdir(exist_ok=True)
    test_dir = Path(tempfile.mkdtemp(prefix="dbeaver-desktop-smoke.", dir=build))
    print(f"DBeaver test installation: {test_dir}", flush=True)
    try:
        smoke(target_app, test_dir)
        shutil.rmtree(test_dir)
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError, KeyboardInterrupt) as error:
        detail = str(error) or type(error).__name__
        sys.exit(f"DBeaver desktop smoke failed: {detail}\nTest installation and logs: {test_dir}")
    print("RelationsDemo opened and disconnected successfully. Test installation removed.")


if __name__ == "__main__":
    main()
