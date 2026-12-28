"""Writes plugins.json, plugins-<hash>.json and repo.json for CloudStream.

Run from the folder that holds "src" and "builds".
"""
import glob
import hashlib
import json
import os
import re
import shutil

ROOT = os.getcwd()
SRC = os.path.join(ROOT, "src")
BUILDS = os.path.join(ROOT, "builds")
REPO = os.environ.get("GITHUB_REPOSITORY", "your-name/hitv-cloudstream")
BRANCH = "builds"
RAW = "https://raw.githubusercontent.com/%s/%s" % (REPO, BRANCH)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return "sha256-" + h.hexdigest()


def read_version():
    path = os.path.join(SRC, "HiTV", "build.gradle.kts")
    with open(path) as f:
        m = re.search(r"version\s*=\s*(\d+)", f.read())
    return m.group(1) if m else "0"


files = {os.path.basename(p): p for p in glob.glob(os.path.join(BUILDS, "*.cs3"))}
version = read_version()

with open(os.path.join(BUILDS, "plugins.json")) as f:
    plugins = json.load(f)

for plugin in plugins:
    name = plugin["url"].rstrip("/").split("/")[-1]
    path = files.get(name)
    if path is None:
        continue
    plugin["fileHash"] = sha256(path)
    plugin["fileSize"] = os.path.getsize(path)
    plugin["url"] = RAW + "/" + name
    plugin["repositoryUrl"] = "https://github.com/" + REPO
    tagged = "%s-v%s.cs3" % (plugin["internalName"], version)
    shutil.copy(path, os.path.join(BUILDS, tagged))

data = json.dumps(plugins, indent=4)
with open(os.path.join(BUILDS, "plugins.json"), "w") as f:
    f.write(data)

list_name = "plugins-%s.json" % hashlib.sha256(data.encode()).hexdigest()[:8]
with open(os.path.join(BUILDS, list_name), "w") as f:
    f.write(data)

# repo.json always points at the same plugins.json path, so a new version
# reaches the app without the user adding the repository again.
repo = {
    "name": "HiTV Repo",
    "description": "HiTV CloudStream plugin repository",
    "manifestVersion": 1,
    "pluginLists": [RAW + "/plugins.json"],
}
with open(os.path.join(BUILDS, "repo.json"), "w") as f:
    json.dump(repo, f, indent=2)

print("wrote", list_name, "version", version)
