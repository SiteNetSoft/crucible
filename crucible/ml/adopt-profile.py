#!/usr/bin/env python3
"""Makes a profile of the class library and of common frameworks out of the recordings of several
programs: for every branch of a method of java.*, jdk.* or sun.*, or of one of the frameworks in
FRAMEWORKS, how often each side was taken, added up over the programs and over the callers it was
recorded under. A build without a recording of its own can take the probabilities of those branches
from it (-H:CrucibleAdoptedProfile).

  adopt-profile.py out.json profile.json ...
  adopt-profile.py --add-to base.json[.gz] out.json profile.json ...

With --add-to, the profile in base is kept as it is, and the branches of the frameworks' methods it
does not have are added to it from the recordings.
"""
import gzip
import json
import sys
from collections import OrderedDict

LIBRARY = ("Ljava/", "Ljdk/", "Lsun/")

# Netty and what is built on it, and the JSON and logging libraries that come with it. Scala's
# library is left out: its collections take their branches differently in each program, and the
# Scala benchmarks ran 4 to 6% slower given what the other programs recorded. Akka's branches
# made akka-uct 1% slower, and Spring's have not been measured on their own.
FRAMEWORKS = ("Lio/netty/", "Lio/vertx/", "Lio/quarkus/", "Lcom/fasterxml/", "Lorg/jboss/", "Lcom/twitter/")


def load(path):
    with (gzip.open(path, "rt") if path.endswith(".gz") else open(path)) as f:
        return json.load(f)


def main(out_path, in_paths, base_path=None):
    prefixes = FRAMEWORKS if base_path else LIBRARY + FRAMEWORKS
    points = OrderedDict()
    producer = None
    for path in in_paths:
        profile = load(path)
        producer = producer or profile["producer"]
        for method in profile["methods"]:
            for cond in method.get("conditionals", []):
                # The first frame is the branch itself; the others are the callers it was inlined into.
                point = cond["ctx"][0]
                if not point.startswith(prefixes):
                    continue
                entry = points.setdefault((point, cond["bci"]), OrderedDict())
                for succ in cond["successors"]:
                    prev = entry.get(succ["bci"])
                    entry[succ["bci"]] = {"key": succ["key"], "bci": succ["bci"],
                                          "count": succ["count"] + (prev["count"] if prev else 0)}
    methods = OrderedDict()
    for (point, bci), successors in points.items():
        if sum(s["count"] for s in successors.values()) == 0:
            continue
        method_id = point.rsplit(":", 1)[0]
        methods.setdefault(method_id, []).append({"ctx": [point], "bci": bci, "successors": list(successors.values())})
    if base_path:
        adopted = load(base_path)
        have = {m["id"] for m in adopted["methods"]}
        added = [{"id": method_id, "calls": 0, "conditionals": conds} for method_id, conds in sorted(methods.items()) if method_id not in have]
        adopted["methods"].extend(added)
        print("%d branches of %d framework methods from %d recordings added to the %d methods of %s" %
              (sum(len(m["conditionals"]) for m in added), len(added), len(in_paths), len(have), base_path))
    else:
        adopted = {"schemaVersion": 3,
                   "producer": {"tool": "CrucibleVM", "graalBase": producer["graalBase"], "imageBuildId": "adopted"},
                   "categories": ["conditionalProfiles"],
                   "methods": [{"id": method_id, "calls": 0, "conditionals": conds} for method_id, conds in sorted(methods.items())]}
        print("%d branches of %d library and framework methods from %d recordings" % (sum(len(c) for c in methods.values()), len(methods), len(in_paths)))
    if out_path.endswith(".gz"):
        # No time stamp in the header, so the same recordings make the same file.
        with open(out_path, "wb") as raw, gzip.GzipFile(fileobj=raw, mode="wb", mtime=0) as f:
            f.write(json.dumps(adopted).encode("utf-8"))
    else:
        with open(out_path, "w") as f:
            json.dump(adopted, f)


if __name__ == "__main__":
    args = sys.argv[1:]
    base = None
    if args[:1] == ["--add-to"]:
        base, args = args[1], args[2:]
    if len(args) < 2:
        sys.exit(__doc__)
    main(args[0], args[1:], base)
