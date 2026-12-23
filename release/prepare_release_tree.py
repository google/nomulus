#!/usr/bin/env python3
# Copyright 2026 The Nomulus Authors. All Rights Reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Prepares the source tree of a release image build.

Adds the internal overlay and pins the Dockerfiles by digest to the copies of
the base images that release/cloudbuild-release.yaml saves for each release.

The builds that start from this repository at a release tag,
release/cloudbuild-nomulus-images.yaml and
release/cloudbuild-proxy-images.yaml, prepare their tree with it, the same way
release/cloudbuild-release.yaml prepares the tree it uploads. Keep the two in
sync.

Usage, from anywhere (the script operates on the tree containing it):
    prepare_release_tree.py clone-internal <repo_url> <tag>
        Clones the internal repository at <tag> into nomulus-internal/.
    prepare_release_tree.py merge-internal
        Copies nomulus-internal/ over the tree, then deletes it and .git/.
    prepare_release_tree.py pin-base-images <project_id> --ubuntu=@<digest>
        <component>...
        Pins <component>/Dockerfile (core, jetty, or proxy) to the release's
        copy of its base image: gcr.io/<project_id>/ubuntu2404@<digest>. A
        <digest> is sha256: and 64 lowercase hex digits. Checks every component
        before editing any Dockerfile, and logs each pin.
    prepare_release_tree.py set-proxy-project <project_id>
        Sets the project in the proxy's Kubernetes manifests.
"""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from typing import Optional, Sequence
import urllib.parse

# The base image that the Dockerfiles name. Keep it in sync with the
# Dockerfiles.
UBUNTU_BASE_IMAGE = "launcher.gcr.io/google/ubuntu2404"
UBUNTU_COPY = "ubuntu2404"
SUPPORTED_COMPONENTS = frozenset(("core", "jetty", "proxy"))
DIGEST_REF_RE = re.compile(r"@sha256:[0-9a-f]{64}")
PROJECT_ID_RE = re.compile(r"[a-z][a-z0-9-]{4,28}[a-z0-9]")
GIT_TAG_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
FROM_UBUNTU_RE = re.compile(
    r"^([ \t]*(?i:FROM)[ \t]+(?:--platform=\S+[ \t]+)?)"
    + re.escape(UBUNTU_BASE_IMAGE)
    + r"(?=[ \t]|$)",
    re.MULTILINE,
)
ALLOWED_REPO_HOST_SUFFIX = ".googlesource.com"
GCOMPUTE_TOOLS_URL = "https://gerrit.googlesource.com/gcompute-tools"
# Reviewed gcompute-tools commit (2024-10-17) for reproducible release builds.
GCOMPUTE_TOOLS_COMMIT = "ab72187a74a08507b2275b3c1d37cd1d47fe73d9"
INTERNAL_DIR_NAME = "nomulus-internal"
UBUNTU_FLAG_PREFIX = "--ubuntu="


def _err(msg: str) -> int:
    print(msg, file=sys.stderr, flush=True)
    return 1


def _usage(prog: str) -> int:
    return _err(
        "Usage:\n"
        f"  {prog} clone-internal <repo_url> <tag>\n"
        f"  {prog} merge-internal\n"
        f"  {prog} pin-base-images <project_id> --ubuntu=@<digest>"
        " <component>...\n"
        f"  {prog} set-proxy-project <project_id>"
    )


def _remove_path(path: Path) -> None:
    if path.is_symlink() or path.is_file():
        path.unlink()
    elif path.is_dir():
        shutil.rmtree(path)


def _is_valid_https_repo_url(repo_url: str) -> bool:
    """Returns True if repo_url is a clean HTTPS URL on the allowed domain."""
    if (
        not repo_url
        or "\\" in repo_url
        or any(
            ch.isspace() or ord(ch) < 0x20 or 0x7F <= ord(ch) <= 0x9F
            for ch in repo_url
        )
    ):
        return False
    try:
        parsed = urllib.parse.urlsplit(repo_url)
        _ = parsed.port
    except ValueError:
        return False
    if (
        parsed.scheme != "https"
        or parsed.username is not None
        or parsed.password is not None
    ):
        return False
    host = parsed.hostname
    if not host or not host.endswith(ALLOWED_REPO_HOST_SUFFIX):
        return False
    prefix = host[: -len(ALLOWED_REPO_HOST_SUFFIX)]
    return bool(prefix) and all(prefix.split("."))


def _is_valid_git_tag(tag: str) -> bool:
    """Returns True if tag is a safe single-component Git/OCI tag name."""
    return (
        bool(GIT_TAG_RE.fullmatch(tag))
        and ".." not in tag
        and not tag.endswith(".")
        and not tag.endswith(".lock")
    )


def _find_merge_symlink(internal_dir: Path, repo_root: Path) -> Optional[Path]:
    """Returns the first symlink in internal_dir or matching repo_root path."""
    for root, dirnames, filenames in os.walk(internal_dir, followlinks=False):
        root_path = Path(root)
        rel_root = root_path.relative_to(internal_dir)
        is_top = rel_root == Path(".")
        dirnames[:] = sorted(
            d for d in dirnames if not (is_top and d == ".git")
        )
        files = sorted(f for f in filenames if not (is_top and f == ".git"))
        for name in dirnames + files:
            src = root_path / name
            if src.is_symlink():
                return src
            dst = repo_root / rel_root / name
            if dst.is_symlink():
                return dst
    return None


def _copy_file(src: str, dst: str) -> str:
    """Copies src to dst, unlinking existing dst first (e.g. read-only)."""
    if os.path.lexists(dst):
        os.unlink(dst)
    return shutil.copy(src, dst)


def _find_symlink_component(repo_root: Path, path: Path) -> Optional[Path]:
    """Returns the first symlink component of path relative to repo_root."""
    current = repo_root
    for part in path.relative_to(repo_root).parts:
        current = current / part
        if current.is_symlink():
            return current
    return None


def _validate_regular_file(repo_root: Path, path: Path) -> Optional[str]:
    """Returns an error if path is not a non-symlink regular file in repo."""
    rel_path = path.relative_to(repo_root)
    symlink = _find_symlink_component(repo_root, path)
    if symlink is not None:
        return f"Refusing to follow symlink: {symlink.relative_to(repo_root)}"
    if not path.exists():
        return f"{rel_path} does not exist."
    if not path.is_file():
        return f"{rel_path} is not a regular file."
    if not path.resolve().is_relative_to(repo_root.resolve()):
        return f"{rel_path} resolves outside repository root."
    return None


def clone_internal(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Clones the internal overlay repository at the given tag."""
    if len(args) != 2:
        return _usage(prog)
    repo_url, tag = args
    if not _is_valid_https_repo_url(repo_url):
        return _err(
            f"repo_url must be an https:// URL on *{ALLOWED_REPO_HOST_SUFFIX}"
            " without credentials, backslashes, invalid ports, whitespace, or"
            " control characters."
        )
    if not _is_valid_git_tag(tag):
        return _err(f"Invalid release tag: {tag!r}.")
    internal_dir = repo_root / INTERNAL_DIR_NAME
    if internal_dir.is_symlink() or internal_dir.exists():
        return _err(f"{INTERNAL_DIR_NAME}/ already exists in {repo_root}.")
    # git-cookie-authdaemon gives git the build's credentials for
    # googlesource.com. It is cloned outside the tree at a pinned commit to
    # keep it out of the build, invoked via sys.executable (it forks rather
    # than re-execing, avoiding shebang rewrites), and left in place for the
    # lifetime of the build step while the daemon runs.
    git_env = {**os.environ, "GIT_ALLOW_PROTOCOL": "https"}
    tools_dir = Path(tempfile.mkdtemp())
    subprocess.run(
        ["git", "clone", "--no-checkout", "--", GCOMPUTE_TOOLS_URL,
         str(tools_dir)],
        cwd=repo_root,
        env=git_env,
        check=True,
    )
    subprocess.run(
        ["git", "-C", str(tools_dir), "checkout", "--detach",
         GCOMPUTE_TOOLS_COMMIT],
        cwd=repo_root,
        check=True,
    )
    tools_rev = subprocess.run(
        ["git", "-C", str(tools_dir), "rev-parse", "HEAD"],
        cwd=repo_root,
        stdout=subprocess.PIPE,
        text=True,
        check=True,
    ).stdout.strip()
    if tools_rev != GCOMPUTE_TOOLS_COMMIT:
        return _err(
            f"gcompute-tools HEAD mismatch: expected {GCOMPUTE_TOOLS_COMMIT},"
            f" got {tools_rev!r}."
        )
    subprocess.run(
        [sys.executable, str(tools_dir / "git-cookie-authdaemon")],
        cwd=repo_root,
        check=True,
    )
    # Fetch refs/tags/<tag> explicitly so a branch cannot shadow a release tag.
    try:
        subprocess.run(
            ["git", "init", "--", INTERNAL_DIR_NAME], cwd=repo_root, check=True
        )
        subprocess.run(
            ["git", "-C", INTERNAL_DIR_NAME, "fetch", "--depth", "1", "--",
             repo_url, f"refs/tags/{tag}"],
            cwd=repo_root,
            env=git_env,
            check=True,
        )
        subprocess.run(
            ["git", "-C", INTERNAL_DIR_NAME, "checkout", "--detach",
             "FETCH_HEAD"],
            cwd=repo_root,
            check=True,
        )
        rev = subprocess.run(
            ["git", "-C", INTERNAL_DIR_NAME, "rev-parse", "HEAD"],
            cwd=repo_root,
            stdout=subprocess.PIPE,
            text=True,
            check=True,
        ).stdout.strip()
    except (subprocess.CalledProcessError, OSError):
        _remove_path(internal_dir)
        raise
    print(f"{INTERNAL_DIR_NAME} {tag} at {rev}", flush=True)
    return 0


def merge_internal(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Copies nomulus-internal/ over repo_root, then removes it and .git."""
    if args:
        return _usage(prog)
    internal_dir = repo_root / INTERNAL_DIR_NAME
    if internal_dir.is_symlink() or not internal_dir.is_dir():
        return _err(
            f"{INTERNAL_DIR_NAME}/ does not exist or is a symlink in"
            f" {repo_root}."
        )
    if not any(entry.name != ".git" for entry in internal_dir.iterdir()):
        return _err(f"{INTERNAL_DIR_NAME}/ contains no files to merge.")
    symlink = _find_merge_symlink(internal_dir, repo_root)
    if symlink is not None:
        return _err(
            f"Refusing to merge symlink: {symlink.relative_to(repo_root)}"
        )
    _remove_path(repo_root / ".git")
    _remove_path(internal_dir / ".git")
    shutil.copytree(
        internal_dir, repo_root, dirs_exist_ok=True, copy_function=_copy_file
    )
    _remove_path(internal_dir)
    return 0


def pin_base_images(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Pins each requested component Dockerfile to the release base digest."""
    if len(args) < 2:
        return _usage(prog)
    project_id = args[0]
    if not PROJECT_ID_RE.fullmatch(project_id):
        return _err(f"Invalid GCP project ID: {project_id!r}.")
    ubuntu_ref = ""
    components: list[str] = []
    for arg in args[1:]:
        if arg.startswith(UBUNTU_FLAG_PREFIX):
            ubuntu_ref = arg[len(UBUNTU_FLAG_PREFIX):]
        elif arg.startswith("-"):
            return _usage(prog)
        else:
            components.append(arg)
    if not components:
        return _usage(prog)

    # Check every component before editing any Dockerfile.
    edits: list[tuple[str, Path, str, str]] = []
    for component in components:
        if component not in SUPPORTED_COMPONENTS:
            return _err(f"Unknown component: {component}")
        # A lookup that finds no image with the release's tag leaves just "@".
        if not DIGEST_REF_RE.fullmatch(ubuntu_ref):
            return _err(
                f"{component} needs --ubuntu=@sha256:<64 hex digits>,"
                f" not '{ubuntu_ref}'."
            )
        rel_path = f"{component}/Dockerfile"
        dockerfile = repo_root / rel_path
        error = _validate_regular_file(repo_root, dockerfile)
        if error is not None:
            return _err(error)
        content = dockerfile.read_text(encoding="utf-8")
        pinned_image = f"gcr.io/{project_id}/{UBUNTU_COPY}{ubuntu_ref}"
        updated, count = FROM_UBUNTU_RE.subn(
            lambda match, pinned=pinned_image: f"{match.group(1)}{pinned}",
            content,
        )
        if count == 0:
            return _err(
                f"{rel_path} doesn't use {UBUNTU_BASE_IMAGE}; update {prog}."
            )
        edits.append((rel_path, dockerfile, updated, pinned_image))

    for rel_path, dockerfile, updated, pinned_image in edits:
        dockerfile.write_text(updated, encoding="utf-8")
        print(f"{rel_path}: {UBUNTU_BASE_IMAGE} -> {pinned_image}", flush=True)
    return 0


def set_proxy_project(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Replaces the first GCP_PROJECT per line in proxy manifests."""
    if len(args) != 1:
        return _usage(prog)
    project_id = args[0]
    if not PROJECT_ID_RE.fullmatch(project_id):
        return _err(f"Invalid GCP project ID: {project_id!r}.")
    k8s_dir = repo_root / "proxy" / "kubernetes"
    symlink = _find_symlink_component(repo_root, k8s_dir)
    if symlink is not None:
        return _err(
            f"Refusing to follow symlink: {symlink.relative_to(repo_root)}"
        )
    manifests = sorted(k8s_dir.glob("proxy-*.yaml"))
    if not manifests:
        return _err("No proxy/kubernetes/proxy-*.yaml manifests found.")
    for manifest in manifests:
        error = _validate_regular_file(repo_root, manifest)
        if error is not None:
            return _err(error)
    for manifest in manifests:
        content = manifest.read_text(encoding="utf-8")
        updated = "\n".join(
            line.replace("GCP_PROJECT", project_id, 1)
            for line in content.split("\n")
        )
        if updated != content:
            manifest.write_text(updated, encoding="utf-8")
    return 0


def main(argv: Sequence[str], *, repo_root: Optional[Path] = None) -> int:
    """Entry point for preparing a release source tree."""
    prog = argv[0]
    if len(argv) < 2:
        return _usage(prog)
    handlers = {
        "clone-internal": clone_internal,
        "merge-internal": merge_internal,
        "pin-base-images": pin_base_images,
        "set-proxy-project": set_proxy_project,
    }
    handler = handlers.get(argv[1])
    if handler is None:
        return _usage(prog)
    root = (
        repo_root
        if repo_root is not None
        else Path(os.path.abspath(__file__)).parent.parent
    )
    try:
        return handler(root, argv[2:], prog)
    except subprocess.CalledProcessError as err:
        return err.returncode if err.returncode > 0 else 128 - err.returncode


if __name__ == "__main__":
    sys.exit(main(sys.argv))
