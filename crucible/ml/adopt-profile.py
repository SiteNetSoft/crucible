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

A recording made with -H:+CrucibleRecordStartupOrder also says in which order the run first entered
each method. For the methods of the library and of the frameworks in STARTUP, the earliest position
over the recordings is kept as the method's firstCall, with or without branches, so that a build
without a recording can lay those methods out first and in that order (-H:+CrucibleAdoptedStartupLayout).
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

# Whose methods' startup order is kept: the library, the frameworks above, and what a service starts
# besides them (Spring, Hibernate, the PostgreSQL driver, Tomcat and the Jakarta APIs, logging, the
# pools and caches) and the runtime itself. The order says nothing about a branch, so it is safe to
# take from frameworks whose branches are not adopted.
STARTUP = LIBRARY + FRAMEWORKS + ("Lorg/springframework/", "Lorg/hibernate/", "Lorg/postgresql/", "Lorg/apache/", "Ljakarta/", "Lorg/slf4j/", "Lch/qos/logback/",
                                  "Lcom/zaxxer/", "Lio/agroal/", "Lio/smallrye/", "Lio/micrometer/", "Lcom/github/benmanes/", "Lorg/antlr/", "Lcom/oracle/svm/", "Lorg/graalvm/")


def load(path):
    with (gzip.open(path, "rt") if path.endswith(".gz") else open(path)) as f:
        return json.load(f)


def main(out_path, in_paths, base_path=None):
    prefixes = FRAMEWORKS if base_path else LIBRARY + FRAMEWORKS
    points = OrderedDict()
    first_call = {}
    producer = None
    for path in in_paths:
        profile = load(path)
        producer = producer or profile["producer"]
        for method in profile["methods"]:
            order = method.get("firstCall", 0)
            if order > 0 and method["id"].startswith(STARTUP):
                first_call[method["id"]] = min(order, first_call.get(method["id"], order))
            # A method inlined into another has no entry of its own in the recording image, so no
            # position; the frames of its branches say where it was inlined, and the method it was
            # inlined into was first entered no later than any code inside it.
            if order > 0:
                for cond in method.get("conditionals", []):
                    for frame in cond["ctx"]:
                        inlined = frame.rsplit(":", 1)[0]
                        if inlined != method["id"] and inlined.startswith(STARTUP):
                            first_call[inlined] = min(order, first_call.get(inlined, order))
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
    def entry(method_id, conds):
        m = {"id": method_id, "calls": 0}
        if method_id in first_call:
            m["firstCall"] = first_call[method_id]
        m["conditionals"] = conds
        return m

    if base_path:
        adopted = load(base_path)
        have = {m["id"]: m for m in adopted["methods"]}
        added = [entry(method_id, conds) for method_id, conds in sorted(methods.items()) if method_id not in have]
        adopted["methods"].extend(added)
        # The order of methods the base already has, or has no branch of, is added too.
        ordered = 0
        for method_id, order in first_call.items():
            if method_id in have:
                if "firstCall" not in have[method_id]:
                    have[method_id]["firstCall"] = order
                    ordered += 1
            elif method_id not in methods:
                adopted["methods"].append(entry(method_id, []))
                ordered += 1
        print("%d branches of %d framework methods from %d recordings added to the %d methods of %s; startup order for %d methods (%d of them new)" %
              (sum(len(m["conditionals"]) for m in added), len(added), len(in_paths), len(have), base_path, len(first_call), ordered))
    else:
        ids = sorted(set(methods) | set(first_call))
        adopted = {"schemaVersion": 3,
                   "producer": {"tool": "CrucibleVM", "graalBase": producer["graalBase"], "imageBuildId": "adopted"},
                   "categories": ["conditionalProfiles"],
                   "methods": [entry(method_id, methods.get(method_id, [])) for method_id in ids]}
        print("%d branches of %d library and framework methods from %d recordings; startup order for %d methods" %
              (sum(len(c) for c in methods.values()), len(methods), len(in_paths), len(first_call)))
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
