#!/usr/bin/env python3
"""Writes THIRD_PARTY_LICENSES.txt from the libraries that are really in the release.

Usage: scripts/make-licenses.py          after a dependency changed
       scripts/make-licenses.py --check  fails if the file is out of date, as in CI

It stops at a library whose license it does not know, so that a person looks at it.
"""
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TARGET = ROOT / "THIRD_PARTY_LICENSES.txt"

# All libraries of these groups have the Apache License 2.0, and none has a NOTICE file.
APACHE_GROUPS = re.compile(r"androidx\..+|org\.jetbrains(\.kotlinx?)?|org\.jspecify|com\.google\.guava")

# The parts of Rust's standard library that are in libsalep_jni.so. Check them when Rust changes:
# llvm-nm shows the crate names in the symbol table of the release.
STD_PARTS = ["addr2line", "adler2", "cfg-if", "gimli", "hashbrown", "libc", "miniz_oxide", "object", "rustc-demangle"]


def run(*command):
    return subprocess.run(command, cwd=ROOT, check=True, stdout=subprocess.PIPE, text=True).stdout


def kotlin_libraries():
    tree = run("./gradlew", "-q", "app:dependencies", "--configuration", "releaseRuntimeClasspath")
    found = {}
    for line in re.findall(r"--- (\S+(?: -> \S+)?)", tree):
        name, _, chosen = line.partition(" -> ")
        group, module, *version = name.split(":")
        found[group, module] = chosen or version[0]
    if not found:
        sys.exit("FAIL: Gradle listed no libraries")
    for (group, module), version in sorted(found.items()):
        # These only point to the library for Android, or to a list of versions.
        if module.endswith("-bom") or any((group, module + end) in found for end in ("-android", "-jvm")):
            continue
        if not APACHE_GROUPS.fullmatch(group):
            sys.exit(f"FAIL: check the license of {group}:{module} and add it to {Path(__file__).name}")
        yield f"{group}:{module} {version}"


def rust_libraries():
    """The name, version, license and folder of every crate, without those that only help to build."""
    metadata = json.loads(run("cargo", "metadata", "--locked", "--format-version", "1"))
    folders = {(p["name"], p["version"]): Path(p["manifest_path"]).parent for p in metadata["packages"]}
    tree = run("cargo", "tree", "--locked", "--package", "salep-jni", "--edges", "normal,no-proc-macro",
               "--target", "aarch64-linux-android", "--prefix", "none", "--format", "{p}|{l}")
    for line in sorted({re.sub(r" \(.*?\)", "", line) for line in tree.splitlines() if line}):
        package, terms = line.split("|")
        name, version = package.split(" v")
        if not name.startswith("salep-"):
            yield name, version, re.split(r" OR |/", terms), folders[name, version]


def read(path):
    return path.read_text(encoding="utf-8").strip("\n")


def bullets(names):
    return "\n".join(f"- {name}" for name in names)


def contents():
    rust = re.search(r'^channel = "(.+)"$', read(ROOT / "rust-toolchain.toml"), re.M)[1]
    texts = Path(run("rustc", "--print", "sysroot").strip()) / "share/doc/rust/licenses"
    apache, mit = [], []
    for name, version, terms, folder in rust_libraries():
        if "Apache-2.0" in terms:
            apache.append(f"{name} {version}")
        elif "MIT" in terms:
            mit.append((f"{name} {version}", read(folder / "LICENSE-MIT")))
        else:
            sys.exit(f"FAIL: check the license of {name}: {' OR '.join(terms)}")

    parts = [
        ("Apache License 2.0", [
            "Kotlin and Android libraries:", bullets(kotlin_libraries()),
            "Rust libraries:", bullets(apache),
            f"The standard library of Rust {rust}, by the Rust Project Developers, and the libraries in it:",
            bullets(STD_PARTS),
            read(texts / "Apache-2.0.txt"),
        ]),
        ("Apache License 2.0 with LLVM exceptions", [
            "- compiler-builtins, a part of Rust's standard library\n- libunwind, from the LLVM Project",
            "The Apache License 2.0 is in part 1. These are the exceptions:",
            read(texts / "LLVM-exception.txt"),
        ]),
        ("Unicode License V3", ["- The character tables in Rust's standard library", read(texts / "Unicode-3.0.txt")]),
    ]
    parts += [(f"MIT License of {name}", [text]) for name, text in mit]

    blocks = [
        "Third-party licenses",
        "SALEP contains the libraries below, or parts of them. Each one belongs to its authors. Where a\n"
        "library offers several licenses, SALEP uses it under the one that is named here.",
    ]
    for number, (title, text) in enumerate(parts, 1):
        blocks += [f"Part {number}: {title}", *text]
    return "\n\n".join(blocks) + "\n"


def main():
    new = contents()
    if sys.argv[1:] == ["--check"]:
        if not TARGET.exists() or TARGET.read_text(encoding="utf-8") != new:
            sys.exit(f"FAIL: {TARGET.name} is out of date. Run scripts/make-licenses.py and read what changed.")
        print(f"PASS: {TARGET.name} names every library in the release")
    else:
        TARGET.write_text(new, encoding="utf-8")


main()
