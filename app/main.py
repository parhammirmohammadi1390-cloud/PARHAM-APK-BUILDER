from __future__ import annotations

import os
import shutil
import stat
import subprocess
import threading
import time
import uuid
import zipfile
from pathlib import Path, PurePosixPath

from fastapi import FastAPI, File, HTTPException, UploadFile
from fastapi.responses import FileResponse, HTMLResponse
from fastapi.staticfiles import StaticFiles

ROOT = Path(os.getenv("PAB_DATA", "/data")).resolve()
HOST_ROOT = Path(os.getenv("PAB_HOST_DATA", str(ROOT))).resolve()
ROOT.mkdir(parents=True, exist_ok=True)

MAX_UPLOAD = int(os.getenv("MAX_UPLOAD_MB", "300")) * 1024 * 1024
MAX_UNPACKED = int(os.getenv("MAX_UNPACKED_MB", "1024")) * 1024 * 1024
MAX_FILES = int(os.getenv("MAX_ZIP_FILES", "20000"))
BUILD_TIMEOUT = int(os.getenv("BUILD_TIMEOUT_SECONDS", "2700"))
BUILDER_IMAGE = os.getenv("ANDROID_BUILDER_IMAGE", "parham-android-builder:latest")

JOBS: dict[str, dict] = {}
LOCK = threading.Lock()
app = FastAPI(title="PARHAM APK BUILDER", version="0.2.0")


def update_job(job_id: str, **values) -> None:
    with LOCK:
        if job_id in JOBS:
            JOBS[job_id].update(values)


def safe_extract(archive: Path, dest: Path) -> None:
    total = 0
    with zipfile.ZipFile(archive) as zf:
        entries = zf.infolist()
        if len(entries) > MAX_FILES:
            raise ValueError(f"تعداد فایل‌های ZIP بیشتر از سقف مجاز ({MAX_FILES}) است.")
        for item in entries:
            name = item.filename
            p = PurePosixPath(name)
            if (not name or p.is_absolute() or ".." in p.parts or
                    name.startswith(("/", "\\\\")) or "\\\\" in name):
                raise ValueError("مسیر غیرمجاز داخل ZIP پیدا شد.")
            mode = (item.external_attr >> 16) & 0xFFFF
            if stat.S_ISLNK(mode):
                raise ValueError("فایل میانبر (symlink) داخل ZIP پذیرفته نمی‌شود.")
            if item.flag_bits & 0x1:
                raise ValueError("ZIP رمزگذاری‌شده پشتیبانی نمی‌شود.")
            total += item.file_size
            if total > MAX_UNPACKED:
                raise ValueError("حجم فایل‌های بازشده از سقف مجاز بیشتر است.")
            target = (dest / Path(*p.parts)).resolve()
            if dest.resolve() not in target.parents and target != dest.resolve():
                raise ValueError("مسیر ناامن داخل ZIP پیدا شد.")
        zf.extractall(dest)


def find_project(root: Path) -> Path:
    candidates = [p.parent for p in root.rglob("gradlew") if p.is_file()]
    if not candidates:
        raise RuntimeError(
            "فایل gradlew پیدا نشد. ZIP باید یک پروژه Android Gradle دارای Gradle Wrapper باشد."
        )
    candidates.sort(key=lambda p: (len(p.relative_to(root).parts), str(p)))
    project = candidates[0]
    if not (project / "settings.gradle").exists() and not (project / "settings.gradle.kts").exists():
        raise RuntimeError("فایل settings.gradle یا settings.gradle.kts کنار Gradle Wrapper پیدا نشد.")
    return project


def run_build(job_id: str, project: Path) -> None:
    folder = ROOT / job_id
    try:
        update_job(job_id, status="building", progress=12,
                   message="پروژه شناسایی شد؛ در حال آماده‌سازی محیط Android SDK.")
        docker = shutil.which("docker")
        if not docker:
            raise RuntimeError("Docker CLI داخل سرویس پیدا نشد.")
        try:
            subprocess.run([docker, "info"], check=True, stdout=subprocess.DEVNULL,
                           stderr=subprocess.PIPE, text=True, timeout=8)
            subprocess.run([docker, "image", "inspect", BUILDER_IMAGE], check=True,
                           stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                           text=True, timeout=8)
        except Exception as exc:
            raise RuntimeError(
                "Docker Engine یا تصویر Android Builder در دسترس نیست. "
                "سرویس را با دستور docker compose up --build اجرا کنید و وضعیت ساخت تصویر را بررسی کنید."
            ) from exc

        host_project = (HOST_ROOT / project.relative_to(ROOT)).resolve()
        if not host_project.exists():
            raise RuntimeError("مسیر پروژه روی میزبان Docker پیدا نشد؛ مقدار PAB_HOST_DATA را بررسی کنید.")

        # The isolated build container runs as an unprivileged user and needs write access
        # only to this extracted, per-job workspace.
        for path in project.rglob("*"):
            try:
                path.chmod(0o777 if path.is_dir() else 0o666)
            except OSError:
                pass
        project.chmod(0o777)

        cmd = [
            docker, "run", "--rm", "--network=bridge",
            "--memory=6g", "--cpus=3", "--pids-limit=256",
            "--user", "1000:1000",
            "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "-e", "HOME=/tmp/home",
            "-e", "GRADLE_USER_HOME=/tmp/gradle",
            "-e", "ANDROID_HOME=/opt/android-sdk",
            "-e", "ANDROID_SDK_ROOT=/opt/android-sdk",
            "-v", f"{host_project}:/workspace:rw",
            "-w", "/workspace",
            BUILDER_IMAGE,
            "bash", "-lc",
            "mkdir -p \"$HOME\" \"$GRADLE_USER_HOME\"; "
            "chmod +x ./gradlew; ./gradlew --no-daemon --stacktrace assembleDebug"
        ]

        update_job(job_id, progress=20,
                   message="Gradle در حال کامپایل است؛ دریافت وابستگی‌ها ممکن است زمان ببرد.")
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, bufsize=1)
        logs: list[str] = []

        def collect_output() -> None:
            assert proc.stdout is not None
            for line in proc.stdout:
                logs.append(line.rstrip())
                update_job(job_id, logs="\\n".join(logs[-300:]))
                if "BUILD SUCCESSFUL" in line:
                    update_job(job_id, progress=88, message="کامپایل موفق شد؛ فایل خروجی در حال بررسی است.")
                elif "BUILD FAILED" in line:
                    update_job(job_id, message="Gradle خطا گزارش کرد؛ گزارش کامل پایین صفحه موجود است.")

        reader = threading.Thread(target=collect_output, daemon=True)
        reader.start()
        try:
            code = proc.wait(timeout=BUILD_TIMEOUT)
        except subprocess.TimeoutExpired:
            proc.kill()
            reader.join(timeout=5)
            raise RuntimeError(f"زمان ساخت از سقف {BUILD_TIMEOUT // 60} دقیقه عبور کرد و متوقف شد.")
        reader.join(timeout=5)
        if code != 0:
            raise RuntimeError("ساخت پروژه ناموفق بود. گزارش Gradle را بررسی کنید.")

        outputs = list(project.rglob("build/outputs/apk/debug/*.apk"))
        if not outputs:
            raise RuntimeError("Gradle موفق بود اما فایل APK در مسیر خروجی debug پیدا نشد.")
        chosen = max(outputs, key=lambda p: p.stat().st_mtime)
        target = folder / "result.apk"
        shutil.copy2(chosen, target)
        update_job(job_id, status="success", progress=100,
                   message="ساخت موفق بود؛ فایل APK آماده دریافت است.",
                   apk_size=target.stat().st_size,
                   apk_name=chosen.name)
    except Exception as exc:
        update_job(job_id, status="failed", progress=100, message=str(exc))


@app.get("/", response_class=HTMLResponse)
def home():
    return (Path(__file__).parent / "index.html").read_text(encoding="utf-8")


@app.get("/api/health")
def health():
    docker = shutil.which("docker") is not None
    daemon = False
    image_ready = False
    if docker:
        try:
            subprocess.run(["docker", "info"], check=True, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=4)
            daemon = True
            subprocess.run(["docker", "image", "inspect", BUILDER_IMAGE], check=True,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=4)
            image_ready = True
        except Exception:
            pass
    return {
        "ok": True, "version": "0.2.0", "docker_cli": docker,
        "docker_daemon": daemon, "builder_image": image_ready,
        "cloud_worker": "not_configured"
    }


@app.post("/api/build")
async def create_build(file: UploadFile = File(...)):
    filename = (file.filename or "").lower()
    if not filename.endswith(".zip"):
        raise HTTPException(400, "فعلاً فقط فایل ZIP پذیرفته می‌شود.")
    jid = uuid.uuid4().hex[:12]
    folder = ROOT / jid
    folder.mkdir(parents=True, exist_ok=False)
    archive = folder / "source.zip"
    size = 0
    try:
        with archive.open("wb") as out:
            while chunk := await file.read(1024 * 1024):
                size += len(chunk)
                if size > MAX_UPLOAD:
                    raise HTTPException(413, f"حجم ZIP از سقف {MAX_UPLOAD // (1024 * 1024)} مگابایت بیشتر است.")
                out.write(chunk)
        source = folder / "source"
        source.mkdir()
        safe_extract(archive, source)
        project = find_project(source)
        archive.unlink(missing_ok=True)
    except HTTPException:
        shutil.rmtree(folder, ignore_errors=True)
        raise
    except (zipfile.BadZipFile, ValueError, RuntimeError) as exc:
        shutil.rmtree(folder, ignore_errors=True)
        raise HTTPException(400, str(exc)) from exc
    except Exception:
        shutil.rmtree(folder, ignore_errors=True)
        raise HTTPException(400, "فایل ZIP قابل پردازش نیست.") from None

    with LOCK:
        JOBS[jid] = {
            "id": jid, "status": "queued", "progress": 5,
            "message": "پروژه بررسی شد و در صف ساخت قرار گرفت.",
            "logs": "", "created": time.time()
        }
    threading.Thread(target=run_build, args=(jid, project), daemon=True).start()
    return {"job_id": jid, "status": "queued"}


@app.get("/api/jobs/{job_id}")
def get_job(job_id: str):
    with LOCK:
        job = JOBS.get(job_id)
        if not job:
            raise HTTPException(404, "شناسه ساخت پیدا نشد یا سرویس دوباره راه‌اندازی شده است.")
        return {k: v for k, v in job.items() if k != "created"}


@app.get("/api/jobs/{job_id}/apk")
def download_apk(job_id: str):
    if not all(c in "0123456789abcdef" for c in job_id) or len(job_id) != 12:
        raise HTTPException(404, "شناسه ساخت نامعتبر است.")
    path = ROOT / job_id / "result.apk"
    if not path.is_file():
        raise HTTPException(404, "APK هنوز آماده نیست.")
    return FileResponse(path, filename="PARHAM-APP-debug.apk",
                        media_type="application/vnd.android.package-archive")


app.mount("/static", StaticFiles(directory=Path(__file__).parent / "static"), name="static")
