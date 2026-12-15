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

# The base image that the Dockerfiles name. Keep it in sync with the
# Dockerfiles.
UBUNTU_BASE_IMAGE = "launcher.gcr.io/google/ubuntu2404"
UBUNTU_COPY = "ubuntu2404"
SUPPORTED_COMPONENTS = frozenset(("core", "jetty", "proxy"))
DIGEST_REF_RE = re.compile(r"@sha256:[0-9a-f]{64}")
GCOMPUTE_TOOLS_URL = "https://gerrit.googlesource.com/gcompute-tools"
INTERNAL_DIR_NAME = "nomulus-internal"
UBUNTU_FLAG_PREFIX = "--ubuntu="


def _usage(prog: str) -> int:
    print(
        "Usage:\n"
        f"  {prog} clone-internal <repo_url> <tag>\n"
        f"  {prog} merge-internal\n"
        f"  {prog} pin-base-images <project_id> --ubuntu=@<digest>"
        " <component>...\n"
        f"  {prog} set-proxy-project <project_id>",
        file=sys.stderr,
        flush=True,
    )
    return 1


def _remove_path(path: Path) -> None:
    if path.is_symlink() or path.is_file():
        path.unlink()
    elif path.is_dir():
        shutil.rmtree(path)


def _copy_overlay(src_dir: Path, dst_dir: Path) -> None:
    """Recursively copies src_dir (including dotfiles) into dst_dir."""
    for entry in src_dir.iterdir():
        dest = dst_dir / entry.name
        if entry.is_symlink():
            if dest.is_symlink() or dest.exists():
                dest.unlink()
            os.symlink(os.readlink(entry), dest)
        elif entry.is_dir():
            dest.mkdir(exist_ok=True)
            _copy_overlay(entry, dest)
        else:
            if dest.is_symlink() or dest.exists():
                dest.unlink()
            shutil.copy(entry, dest)


def clone_internal(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Clones the internal overlay repository at the given tag."""
    if len(args) != 2:
        return _usage(prog)
    repo_url, tag = args
    # git-cookie-authdaemon gives git the build's credentials for
    # googlesource.com. It is cloned outside the tree to keep it out of the
    # build, and left in place for the lifetime of the build step while the
    # daemon runs.
    tools_dir = Path(tempfile.mkdtemp())
    subprocess.run(
        ["git", "clone", GCOMPUTE_TOOLS_URL, str(tools_dir)],
        cwd=repo_root,
        check=True,
    )
    daemon_path = tools_dir / "git-cookie-authdaemon"
    daemon_text = daemon_path.read_text(encoding="utf-8")
    daemon_path.write_text(
        daemon_text.replace("/usr/bin/python", "/usr/bin/python3"),
        encoding="utf-8",
    )
    subprocess.run([str(daemon_path)], cwd=repo_root, check=True)
    subprocess.run(
        [
            "git",
            "clone",
            "--depth",
            "1",
            "--branch",
            tag,
            repo_url,
            INTERNAL_DIR_NAME,
        ],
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
    print(f"{INTERNAL_DIR_NAME} {tag} at {rev}", flush=True)
    return 0


def merge_internal(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Copies nomulus-internal/ over repo_root, then removes it and .git."""
    if args:
        return _usage(prog)
    internal_dir = repo_root / INTERNAL_DIR_NAME
    if not internal_dir.is_dir():
        print(
            f"{INTERNAL_DIR_NAME}/ does not exist in {repo_root}.",
            file=sys.stderr,
            flush=True,
        )
        return 1
    if not any(entry.name != ".git" for entry in internal_dir.iterdir()):
        print(
            f"{INTERNAL_DIR_NAME}/ contains no files to merge.",
            file=sys.stderr,
            flush=True,
        )
        return 1
    _remove_path(repo_root / ".git")
    _remove_path(internal_dir / ".git")
    _copy_overlay(internal_dir, repo_root)
    _remove_path(internal_dir)
    return 0


def pin_base_images(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Pins each requested component Dockerfile to the release base digest."""
    if len(args) < 2:
        return _usage(prog)
    project_id = args[0]
    if not project_id:
        return _usage(prog)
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
            print(
                f"Unknown component: {component}", file=sys.stderr, flush=True
            )
            return 1
        # A lookup that finds no image with the release's tag leaves just "@".
        if not DIGEST_REF_RE.fullmatch(ubuntu_ref):
            print(
                f"{component} needs --ubuntu=@sha256:<64 hex digits>,"
                f" not '{ubuntu_ref}'.",
                file=sys.stderr,
                flush=True,
            )
            return 1
        rel_path = f"{component}/Dockerfile"
        dockerfile = repo_root / rel_path
        # Fail rather than leave the Dockerfile on the public base image.
        if not dockerfile.is_file():
            print(
                f"{rel_path} does not exist.",
                file=sys.stderr,
                flush=True,
            )
            return 1
        content = dockerfile.read_text(encoding="utf-8")
        if UBUNTU_BASE_IMAGE not in content:
            print(
                f"{rel_path} doesn't use {UBUNTU_BASE_IMAGE}; update {prog}.",
                file=sys.stderr,
                flush=True,
            )
            return 1
        pinned_image = f"gcr.io/{project_id}/{UBUNTU_COPY}{ubuntu_ref}"
        edits.append((rel_path, dockerfile, content, pinned_image))

    for rel_path, dockerfile, content, pinned_image in edits:
        dockerfile.write_text(
            content.replace(UBUNTU_BASE_IMAGE, pinned_image),
            encoding="utf-8",
        )
        print(f"{rel_path}: {UBUNTU_BASE_IMAGE} -> {pinned_image}", flush=True)
    return 0


def set_proxy_project(repo_root: Path, args: Sequence[str], prog: str) -> int:
    """Replaces the first GCP_PROJECT per line in proxy manifests."""
    if len(args) != 1 or not args[0]:
        return _usage(prog)
    project_id = args[0]
    manifests = sorted(
        (repo_root / "proxy" / "kubernetes").glob("proxy-*.yaml")
    )
    if not manifests:
        print(
            "No proxy/kubernetes/proxy-*.yaml manifests found.",
            file=sys.stderr,
            flush=True,
        )
        return 1
    for manifest in manifests:
        content = manifest.read_text(encoding="utf-8")
        updated = "\n".join(
            line.replace("GCP_PROJECT", project_id, 1)
            for line in content.split("\n")
        )
        manifest.write_text(updated, encoding="utf-8")
    return 0


def main(argv: Sequence[str], *, repo_root: Optional[Path] = None) -> int:
    """Entry point for preparing a release source tree."""
    prog = argv[0]
    if len(argv) < 2:
        return _usage(prog)
    subcommand = argv[1]
    sub_args = argv[2:]
    root = (
        repo_root
        if repo_root is not None
        else Path(os.path.abspath(__file__)).parent.parent
    )
    handlers = {
        "clone-internal": clone_internal,
        "merge-internal": merge_internal,
        "pin-base-images": pin_base_images,
        "set-proxy-project": set_proxy_project,
    }
    handler = handlers.get(subcommand)
    if handler is None:
        return _usage(prog)
    try:
        return handler(root, sub_args, prog)
    except subprocess.CalledProcessError as err:
        return err.returncode if err.returncode > 0 else 128 - err.returncode


if __name__ == "__main__":
    sys.exit(main(sys.argv))
