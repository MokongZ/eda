"""Run the Gate 13 PG checks in a fresh, loopback-only PostgreSQL cluster."""
import argparse
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def ensure_console_dist(env):
    dist = ROOT / "frontend/dist"
    required = [dist / name for name in ("index.html", "app.js", "app.css")]
    if all(p.is_file() for p in required):
        return
    npm = shutil.which("npm", path=env.get("PATH"))
    if not npm:
        raise RuntimeError(
            "Missing frontend/dist/{index.html,app.js,app.css} and npm is not in PATH. "
            "Run `npm --prefix frontend run build` before running verify_local_pg.py."
        )
    subprocess.run([npm, "--prefix", "frontend", "run", "build"], cwd=ROOT, check=True, env=env)


def verify(pg, mvn, driver, maven_args, live_browser=False, npx_bin=None):
    # Ignore inherited connection settings, including PGHOST and any acceptance URL.
    env = {k: v for k, v in os.environ.items() if not k.startswith(("PG", "EDA_"))}
    ensure_console_dist(env)
    if live_browser:
        env["EDA_LIVE_BROWSER_E2E"] = "true"
        if npx_bin:
            env["EDA_NPX_BIN"] = str(npx_bin)
    password = secrets.token_hex(32)
    user = "eda_test"
    env.update(PGPASSWORD=password, EDA_REF_PG_USER=user, EDA_REF_PG_PASSWORD=password)

    def run(*cmd, **kw):
        subprocess.run(cmd, cwd=ROOT, check=True, env=env, **kw)

    with tempfile.TemporaryDirectory(prefix="eda-pg-") as tmp:
        root = Path(tmp)
        data = root / "data"
        run(pg / "initdb", "-D", data, "-U", user, "-A", "scram-sha-256",
            "--pwfile=/dev/stdin", "--locale=C", "-E", "UTF8", input=(password + "\n").encode())
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = str(sock.getsockname()[1])
        ctl = [pg / "pg_ctl", "-D", data, "-w"]
        run(*ctl, "-l", root / "pg.log", "-o", f"-h 127.0.0.1 -p {port} -k ''", "start")
        try:
            def fresh(name):
                db = "eda_ref_" + name
                run(pg / "createdb", "-U", user, "-h", "127.0.0.1", "-p", port, db)
                env["EDA_REF_PG_URL"] = f"jdbc:postgresql://127.0.0.1:{port}/{db}"

            for stage in (6, 7, 9):
                fresh(f"http{stage}")
                test = 6 if stage == 6 else 7
                for n in (6, 7, 9):
                    env[f"EDA_P{n}_HTTP_ACCEPTANCE"] = str(n in (test, stage)).lower()
                env["EDA_STAGE2_PG_ACCEPTANCE"] = "false"
                run(mvn, *maven_args, "test", f"-Dtest=PlatformP{test}HttpAcceptanceTest")
            fresh("stage2mvp")
            for n in (6, 7, 9):
                env[f"EDA_P{n}_HTTP_ACCEPTANCE"] = "false"
            env["EDA_STAGE2_PG_ACCEPTANCE"] = "true"
            run(mvn, *maven_args, "test", "-Dtest=Stage2MvpPgAcceptanceTest")
            classes = root / "classes"
            classes.mkdir()
            source = ROOT / "src/main/java/com/eda"
            run("javac", "--release", "17", "-d", classes, *source.glob("platform/*.java"),
                *source.glob("product/*.java"), source / "delivery/protocol/PlatformWireV2.java",
                source / "delivery/protocol/ReceiverProtocol.java", source / "domain/enums/AccessMode.java",
                source / "domain/model/CanonicalTypedValue.java", *ROOT.glob("reference/*.java"))
            run("java", "-cp", classes, "MappingPublicationSmoke")
            for stage, script in [(4, "run_pg_wire_acceptance"), (6, "run_p6_pg_acceptance")]:
                fresh(f"ledger{stage}")
                run("python3", "-B", f"reference/{script}.py", "--classes", classes, "--driver", driver)
            for stage in (7, 9):
                fresh(f"ledger{stage}")
                run("java", "-cp", str(classes) + os.pathsep + str(driver), f"PlatformP{stage}PgAcceptance",
                    "docs/migrations", root / f"files{stage}")
        finally:
            run(*ctl, "-m", "fast", "stop")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-bin", type=Path, required=True)
    parser.add_argument("--driver", type=Path, required=True)
    parser.add_argument("--mvn", default=shutil.which("mvn") or "mvn")
    parser.add_argument("--live-browser", action="store_true", help="Also run Playwright live E2E against Spring+PG")
    parser.add_argument("--npx", default=None, help="Optional path to npx binary for --live-browser")
    options, args = parser.parse_known_args()
    verify(options.pg_bin.resolve(strict=True), options.mvn, options.driver.resolve(strict=True), args,
           live_browser=options.live_browser, npx_bin=options.npx)
