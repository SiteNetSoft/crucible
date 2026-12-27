# CrucibleVM

Open-source profile-guided optimization for GraalVM Community Edition `native-image`.

> **Alpha.** Measured, and checked for identical output, on a handful of benchmarks; not yet on
> the breadth of code a production compiler has to get right. Options and the profile format may
> change. Keep a build without it to compare against, and [report anything that
> miscompiles](https://github.com/SiteNetSoft/crucible/issues/new?template=1_wrong_output.yml); see
> [CONTRIBUTING.md](../CONTRIBUTING.md).

You build your program once so that it records how it runs, run it on a workload that looks like
production, and build it again with what it recorded. The second build knows which branches go
which way, which methods the time is spent in, and where calls actually land, and compiles
accordingly.

## Quick start

    crucible/pgo.sh --name app --run '$APP <your workload arguments>' -- -cp app.jar com.example.Main

builds an image that records, runs your workload on it, builds an optimized image that samples
call stacks, runs the workload again, adds the stacks to the profile and builds `./app`, the image
to ship. The arguments after `--` go to `native-image` as they are (`-jar app.jar` works too); in
`--run`, `$APP` is the image to run, and the workload has to let it exit normally, which is when it
writes what it recorded, so stop a service with SIGTERM. `--no-samples` stops after the counted
profile, one run and two builds. The stacks go into the profile whatever their number: on eighteen
programs whose workloads ran 1 to 40 s and took 4 to 475 samples, the image built with them is 0.8%
faster over all than the one from the counts alone, 2 to 3% on Rhino and JTS, and never more than 1.5%
slower (2026-12-14; until then the script required 500 samples and left such programs on the counts).
`--min-samples N` restores a threshold. Work files are in `.crucible-pgo/app/`.

For a service, the workload is a small script that starts it, puts load on it and stops it:

    #!/usr/bin/env bash
    "$APP" --server.port=8080 & PID=$!
    until curl -sf -o /dev/null http://127.0.0.1:8080/; do sleep 0.1; done
    oha -z 20s http://127.0.0.1:8080/        # or wrk, hey, a test suite: whatever looks like production
    oha -z 20s http://127.0.0.1:8080/vets
    kill -TERM $PID; wait $PID

    crucible/pgo.sh --name petclinic --run ./workload.sh -- <Spring's native-image arguments> --install-exit-handlers

`--install-exit-handlers` lets SIGTERM end the image normally. Built this way, Spring PetClinic
serves its `/` 11% and `/vets` 26% more requests a second than Oracle's profile-guided binary; the
whole command takes about a quarter of an hour.

The steps one at a time:

## Using it

    source crucible/env.sh
    cd substratevm

    # 1. an image that records
    mx native-image -O3 -cp app.jar -o app-recording \
        -H:+UnlockExperimentalVMOptions -H:+CrucibleInstrument com.example.Main

    # 2. run it on a representative workload; it writes crucible-profile.json when it exits
    ./app-recording <the usual arguments>

    # 3. the image you ship
    mx native-image -O3 -cp app.jar -o app \
        -H:+UnlockExperimentalVMOptions -H:CrucibleProfile=crucible-profile.json com.example.Main

The recording image runs about twice as slow as normal on one thread and somewhat more on several, and is around 100 MB.
It writes the profile when the process exits normally; `-XX:CrucibleProfileOutput=<path>` moves it
and `-XX:CrucibleProfileDumpInterval=<seconds>` also writes it periodically, for a service that is
killed rather than stopped.

The second build says what it made of the profile:

    Crucible: the profile saw 348 methods run, 307 of them (88.2%) are in this image, accounting
              for 96.9% of the calls it counted; of the 3 outside the class library and the VM, 3 (100.0%) are.
    Crucible: applied 16666 of 45338 conditional profile lookups (36.8%) ...
    Crucible: loop range split considered 5 hot counted loops, split 4, folded 24 checks.

The first line becomes a warning when the profile does not fit the program: recorded from other
code, or from this code some versions ago. A stale profile still applies wherever names happen to
agree and quietly does nothing elsewhere, so look at that line.

### More than one run

    python3 crucible/samples/merge-profiles.py merged.json run1.json run2.json ...

Counts add. One run reaches a few hundred methods out of several thousand; different workloads
merged reach more, and that matters more than any tuning.

### Sampled call stacks

Counters say how often a thing happened, not under which caller. A time sampler does, and its
stacks can be added to a profile:

    mx native-image ... --enable-monitoring=jfr -H:+SignalHandlerBasedExecutionSampler -o app-jfr ...
    ./app-jfr -XX:StartFlightRecording=filename=run.jfr <the usual arguments>
    jfr print --json --stack-depth 64 --events jdk.ExecutionSample run.jfr > run.json
    python3 crucible/samples/jfr-to-samples.py crucible-profile.json run.json profile-with-stacks.json

Sample an ordinary optimized image, not the recording one. Both flags matter: the default sampler's
stacks stop at the safepoint, and `jfr print` cuts stacks to five frames unless told otherwise. With
stacks in the profile, which methods are hot is measured rather than inferred, the inliner is
told where each call goes in each calling context, and a method that takes a real share of the run
under one caller is compiled again for that caller (`CrucibleContextClones`).

Samples count time, not calls, so a receiver that is called often and returns quickly can be
missing from them, and a method compiled for everyone loses the inlining the counted receivers gave
it: future-genetic ran 33% slower and scala-doku 48%. So when the profile has stacks, the build
takes their receivers in the copies only, which is where they tell one caller's pipeline from
another's (`-H:-CrucibleSampledTargetsOutsideCopies`); gives the hot methods and the copies the
budget Oracle's builder gives a hot unit (`-H:+CrucibleHotInliningBudget`); and answers a call in a
copy that the stacks caught too seldom from the counted receivers along the same path
(`-H:+CrucibleSampledCountedFallback`). All three are the defaults with stacks, and can be turned off.
With the first two, on GraalVM 25.3,
the twelve Renaissance benchmarks run 3.4% faster than from the counted profile alone over six
rounds, akka-uct 6%, scrabble 6%, future-genetic, reactors and par-mnemonics 4 to 5%, and none of
them slower; the geometric mean against Oracle's binary goes from 0.955 to 0.922. Spring PetClinic,
Quarkus, and the five samples run the same or faster, BenchPGO 6%. The copies need the larger budget: without them it makes rx-scrabble 3 to 5% slower.
`-H:CrucibleHotBonusWhileExpanding=50`, which makes the inliner look sooner into the calls the
samples saw time spent under, adds 1.5% on Renaissance (scrabble 5%, scala-kmeans 4%) and costs
PetClinic 3 to 4%.
See `docs/issues/2026-09-30-samples-count-time-not-calls.md`.

### A profile recorded by Oracle GraalVM

    python3 crucible/samples/iprof-to-crucible.py default.iprof crucible-profile.json

Call counts, branches, receiver types and sampled stacks carry over. On the sample workloads a
converted profile drives the build as well as one of our own.

## What it does

| | |
| --- | --- |
| Branch probabilities | counted in every place a method is inlined, including the places where the compiler could decide the branch and removed it, so that what is recorded for a calling context has both sides of it; applied before inlining, so layout, inlining and the loop optimizations all see them |
| Loop range splitting | a hot counted loop whose checks the profile saw go one way nearly always is run in three parts, the middle one without the checks; this is also what lets the vectorizer take it |
| Unrolling past a thrown check | opt-in, `-H:+PartialUnrollSinkBranches`: a hot counted loop whose only branches leave for good, such as a bounds check that throws, is partially unrolled like a loop without them; the stock unroller refuses any loop with a branch. zxing 2% faster (its gap to Oracle's profiled image from 3% to 1%); nothing measurable on the fourteen Renaissance benchmarks or the other twenty programs, image at most 1% larger |
| Receiver types | counted at every virtual call in every place its method is inlined, including the places where the compiler could work the receiver out and the call is no longer virtual, so that what is recorded for a call is everything that came through it; the inliner tests for the common receivers first and inlines their methods |
| Call counts | of every method, inlined or not |
| The collector | its branches are counted as the program's are, so a program that spends its time collecting gets a collector laid out for what its heap looks like |
| Cold code | a method the run never reached, or entered at most 30 times while doing next to none of the work, inlines nothing and is compiled for size, which roughly halves the machine code of an image |
| `System.arraycopy` | not profile work, but found by it: the community edition copied arrays with a scalar loop and a write barrier per reference, three to eight times slower than Oracle's. Copies go to the C library's `memmove` now, references are card-marked once per copy, and a copy between arrays of a known type is checked inline; level with Oracle on primitive copies and ahead on reference copies |
| `java.util.zip` without JNI | on since 2026-12-14 (`-H:-CrucibleDirectZlib` goes back through JNI), not profile work either: the JDK's `Inflater`, `Deflater`, `CRC32` and `Adler32` reach the zlib that is linked into the image through JNI, and in the community edition each call enters and leaves the isolate and pins the arrays, so a stream read or written a byte at a time (`DataInputStream` over a `GZIPInputStream`, `DataOutputStream` over a `GZIPOutputStream`, `CheckedInputStream`) pays that per byte. With the option the natives call zlib on the arrays' memory with no transition and nothing pinned. Apache Tika, whose start-up reads its encoding detector's tables that way, goes from 41.4 to 15.7 s on the website's workload (Oracle's binary 43.9) in 151 MB instead of 200, the output the same; 8 MB written and read back a byte at a time through gzip take 1.7 s instead of 5.1 (the JVM 3.0); the other twenty programs level, their outputs the same. |
| Code layout | the code section is ordered by how often each method ran |
| Hot methods below `-O3` | are compiled the way `-O3` would compile them: its inliner settings, partial unrolling and loop vectorization, which the default level otherwise holds back for every method alike. On the samples a profiled `-O2` image runs as fast as a profiled `-O3` one and stays the size of an `-O2` one |
| The class library's branches, without a profile | are given the probabilities recorded for them in other programs, from a profile of the library that is built into the builder (4,900 to 6,100 branches an image; the branches that leave a loop are left alone). On by default since 2026-10-13; `-H:-CrucibleLibraryProfile` turns it off. A build with a profile of its own, or one that records, does not use it. The library's part was recorded from the fourteen Renaissance benchmarks among others, so their numbers above have their own recordings in it; with each given only what the other programs recorded, the fourteen come to 0.899 and 0.883 of Oracle's default binary in two sessions against 0.896 and 0.886 with their own recordings in it (three rounds each, 2026-12-06), so the whole is not flattered; mnemonics alone runs 2.4 to 2.8% slower on the others' recordings |
| Framework branches, without a profile | the profile built into the builder also covers Netty, Vert.x, Quarkus, Jackson, JBoss and Twitter's libraries (9,895 branches more). Each program measured with only what the other programs recorded: Quarkus 2.5% more requests a second, finagle-http 7% and finagle-chirper 6% faster, both ahead of Oracle's default binaries; the rest level (2026-11-30). Scala's and Akka's libraries are left out: borrowed probabilities made their programs slower. `-H:-CrucibleLibraryProfile` turns it off with the library's |
| Code laid out in startup order, without a profile | the kernel keeps a 64 KB block of code around every page a startup touches, so laid out by name a Quarkus service keeps 2.6 times the code it ran resident. The recordings of three services (the Quarkus and Spring fruits services and Spring PetClinic) also say in which order their startups first entered the methods of the library and the frameworks (32,200 methods); Since 2026-12-14 every image built without a profile puts those first in that order (`-H:-CrucibleAdoptedStartupLayout` restores the order by name). Without a profile, same session, three rounds: Quarkus 64 MB resident after the first request instead of 84 (Oracle 70), 147 instead of 162 under load, first request 10% sooner, 2% more requests a second; Spring fruits 158 instead of 192 (Oracle 166) and 280 instead of 309 under load, 2% more requests a second; PetClinic 167 instead of 212 (Oracle 181), its code resident 51 MB instead of 92 (Oracle 63), 4% more requests a second. Opt-in. |
| Branches that throw, without a profile | a branch whose one side goes straight to a `throw`, or makes an exception on its way, is taken to rarely go that way (probability 1e-4), as the compiler already assumes for the exceptions it inserts itself, so the inliner spends its budget on the usual path. Fourteen Renaissance benchmarks without a profile: 0.990 and 0.994 of the time without it in two sessions (2026-11-27). On by default since 2026-11-28; `-H:-CrucibleThrowPaths` turns it off |

## How it compares

An image is built at `-O3` unless you ask for another level, with a profile as Oracle's `native-image` does when it is given one, and without a profile too: the default level's inliner holds back the one setting that matters there, and holding back the rest costs size without buying speed, so the default level with that setting restored is slower and 5% larger than `-O3` (the fourteen Renaissance benchmarks, Quarkus and Spring, 2026-11-15).
Give `-O2` if you want the smaller image, which is 4 to 8% smaller with a profile and 8% without, and the build a quarter shorter.
On the samples a profile-guided image at `-O2` runs as fast as one at `-O3`; on most of the Renaissance benchmarks it is 10 to 45% slower.

CrucibleVM is now based on GraalVM 25.6.5.1 (JDK 25.0.5.1), since 0.9.0 (2026-12-16). Against 0.8.0, on 25.4.4.1.1, on the same machine: the fourteen Renaissance benchmarks run in 0.990 of the time and 0.97 of the peak memory with a profile and 1.017 of the time without, the twenty-one programs in 0.995 and 1.012, the services the same; against Oracle GraalVM 25.6.5.1 the fourteen come to 0.897 of its time with a profile and 0.895 without, the twenty-one programs to 0.828 and 0.758, and Quarkus and Spring Boot serve 10% and 40% more requests a second with a profile, 30% and 54% without. The 1 to 2% without a profile is not the library's profile, which was recorded on JDK 25.0.4 and applies to as many branches on 25.6 (4,890 against 4,889 on philosophers): it is the loop phases new in 25.6, peeling by simulation and strip mining above all, which slow akka-uct by 10%, philosophers by 6% and future-genetic by 3.5%; with them off those three run as on 0.8.0 (2026-12-16). On GraalVM 25.4.4.1.1, with its defaults, over fourteen Renaissance benchmarks against Oracle's profile-guided binary, it comes to 0.913 of Oracle's time from a counted profile and 0.890 from one with sampled stacks (one session of five rounds, 2026-10-08), behind on two: rx-scrabble by 4 to 8% and scala-stm-bench7 by 2%. Control flow duplication stays on with a profile, with the pass that moves what it puts on every path back onto the paths that use it, and the collector prefetches what the objects it copies point to once a collection copies more than fits in the caches (scrabble 20% faster). Spring PetClinic's `/` and `/vets` serve about 10% and 25% more requests a second than Oracle's binary, Quarkus about 7%.
Since 2026-10-11 a recording also lists the types the run locked, and the types it used without locking them are built without a monitor slot: over the fourteen, 0.871 of Oracle's time against 0.881 in the same session, scala-stm-bench7 now 3.4% ahead, and rx-scrabble, by 2%, the one benchmark behind.
See `docs/issues/2026-10-03-graalvm-25-4.md`.

Without a profile, at the default level, the fourteen ran at 1.159 of Oracle's default binary until 2026-10-12, scala-kmeans at twice its time and scala-doku at 1.8: an upstream change from August 2026 sets the inliner's exploration to its minimum at `-O2`, and the hosted policy scales every budget the inliner has by that value, so the typical graph size and the invoke bonuses go to zero and the default level inlines next to nothing. The exploration is left at its middle now and the default level gets the `-O3` typical graph size; the rest of what `-O2` holds back stays held back. Over the fourteen, 0.939 of Oracle's default binary's time (five rounds, same session), ahead on twelve and behind by 1% on mnemonics and rx-scrabble; the images are 17% larger than Oracle's and 48% larger than before, and a build takes a third longer than before and a tenth less than Oracle's. The full `-O3` inliner budget would give 0.921 for images 14% larger again and builds 11% longer again, and is slower on five of the fourteen. Since 0.5.0 a build with no level is an `-O3` build (see the first paragraph of this section).
With the library's profile on top, which is the default since 2026-10-13, the fourteen are at 0.917 of Oracle's default binary, ahead on thirteen and level on rx-scrabble; it gives the services 3 to 5% (finagle-chirper 0.99 to 0.94, finagle-http 0.98 to 0.95) and philosophers 6%, and costs under 1% on future-genetic and scala-doku.

Same machine, each binary checked for identical output or answering every page with 200, 2026-11-14 to 16, on the tree
released as 0.5.0. Time of the profile-guided binary from each compiler; lower is better. The samples are built from counted
recordings, medians of eleven runs; the Renaissance benchmarks from sampled stacks, the median of three sessions; the
services from counted recordings, medians of three rounds.

| workload | Oracle GraalVM | CrucibleVM |
| --- | --- | --- |
| GameOfLife (Oracle's own example) | 3.40 s | **2.91 s** |
| ArrayBench | 1.19 s | **0.30 s** |
| BranchBench | 0.55 s | **0.54 s** |
| JsonBench | 1.56 s | **1.36 s** |
| BenchPGO | 0.37 s | **0.32 s** |
| Renaissance, fourteen benchmarks, geometric mean of the time | 1 | **0.82** |
| Quarkus REST/JSON quickstart, requests a second on `/fruits` | 90,100 | **95,900** |
| Spring PetClinic, requests a second on `/vets` (JSON) | 36,800 | **45,900** |

Over three sessions CrucibleVM is ahead on thirteen of the fourteen Renaissance benchmarks with a profile, in 0.85 of Oracle's peak memory by geometric mean: scrabble by 37%, par-mnemonics by 32%, akka-uct by 30%, scala-doku and reactors by 24 to 25%, fj-kmeans and mnemonics by 20%, scala-stm-bench7 by 15%, finagle-chirper and future-genetic by 11%, and finagle-http, philosophers and scala-kmeans by 5 to 6%. It is behind on rx-scrabble by 2%: Oracle's young generation holds a whole iteration of the benchmark, where CrucibleVM's collects once inside each, and the time ratio that removes that collection costs the fourteen a fifth more memory. The sessions give 0.822, 0.822 and 0.820. The tree of 2026-11-23, with the prefetch trial, the escape analysis every round and the two run-time fixes merged, gives 0.817 and 0.809 in two sessions, in 0.79 and 0.86 of Oracle's memory, ahead on the same thirteen: scrabble by 44%, par-mnemonics by 32%, akka-uct by 29%, scala-doku and reactors by 25%, fj-kmeans and mnemonics by 18%, scala-kmeans by 17%, scala-stm-bench7 by 12%, future-genetic by 10%, finagle-chirper by 6%, finagle-http by 5% and philosophers by 3%, and behind on rx-scrabble by 2%. Without a profile, both builders at `-O3`, the fourteen come to 0.907 of Oracle's time in 0.81 of its memory, ahead on nine, level on par-mnemonics and scala-kmeans, and behind on finagle-http by 6.5%, finagle-chirper by 5.7% and rx-scrabble by 4.7%; the images are 1 to 2% smaller than Oracle's, and a build takes 0.78 of the time Oracle's builder takes.
BranchBench and BenchPGO lose 17% and 9% to control flow duplication, which the fourteen gain 0.7% from (see the page above).

The Quarkus application of Quarkus's Spring comparison also comes in a virtual-thread variant, its REST resource under `@RunOnVirtualThread`, which spends more of its time in compiled code and parks its request threads' stacks in the heap. Measured on 2026-11-23 the way the comparison's perf lab does, the application on two cores under `-Xmx512m`, medians of three rounds, it answers 14,797 requests a second with a profile where Oracle's binary answers 14,151 and the JVM 13,910, in 96 MB against Oracle's 171; the plain variant answers 15,877, 15,144 and 14,703. Without a profile 10,071 against 8,698, 10,688 against 9,467 on the plain variant. The virtual variant costs every runtime 5 to 8%, and not in the collector: under the same load the collector takes 4.2% of the time on the virtual variant and 4.6% on the plain one (Oracle's 5.1% and 5.0%), the parked stacks it keeps alive being small.

With each collector choosing its heap and a profile, CrucibleVM's binary peaks in less memory than Oracle's on ten of the fourteen (reactors 690 MB against 1,142, fj-kmeans 320 against 678, akka-uct 806 against 926, scala-doku 84 against 133, mnemonics 306 against 377, finagle-chirper 315 against 376, scala-stm-bench7 347 against 389, finagle-http 104 against 132, rx-scrabble 129 against 153, par-mnemonics 299 against 315), in about the same on three (future-genetic, philosophers, scala-kmeans), and in more on scrabble, 336 MB against 183 (the median of the three sessions above).
akka-uct's memory buys it a little: on 2026-10-10, with `-Xmx700m`, it ran as fast, 12.1 s an iteration against 12.0, in 723 MB; on 2026-10-25, three rounds, the uncapped binary runs 10.1 to 10.7 s in 1.9 to 2.1 GB, `-Xmx1g` 10.9 to 11.2 s in 1.05 GB and `-Xmx700m` 11.4 to 11.7 s in 722 MB, against Oracle's 13.3 to 14.2 s in 0.95 to 1.03 GB. The program spends half its time in young collections at any young size, the share the policy grows the young generation to reach, and promotes 8 to 10% of what it allocates at every size, so the growth saves the per-collection cost and nothing else; below 700 MB it slows down, 14.1 s with `-Xmx500m`, and `-XX:SerialGCTimeRatio=6` goes the other way, 9.9 s in 4 GB.
On the tree of 2026-11-02, four rounds measured on 2026-11-03, a cap now costs akka-uct little and scrabble a quarter: akka-uct runs 8.8 s in 1,171 MB uncapped and about 9.0 s in 879 MB with `-Xmx1g`, against Oracle's 13.4 s in 1,037 MB; scrabble runs 161 ms in 347 MB uncapped, 198 ms in 220 MB with `-Xmx384m`, 208 in 179 with `-Xmx256m` and 218 in 162 with `-Xmx192m`, against Oracle's 268 in 179 to 234, and needs `-Xmx768m` (171 ms, 333 MB) to come close to uncapped. A cap above what the program peaks at still costs it, because the young generation the policy chooses is a share of the most it may use.
The other way, the initial heap is 128 MB, so the young generation starts at 64 MB, and `-Xms` raises it (`-Xmn` sets only the most it may grow to). With `-Xms256m` the fourteen take 0.990 of the time and peak in 1.29 times the memory, most of it on the small ones (philosophers 108 MB against 60): rx-scrabble 2.1% faster, from 2.8% behind Oracle's binary to under 1%, in 152 MB against Oracle's 153, philosophers 3.3%, finagle-chirper 2.8%, mnemonics 2.4%, reactors 1.3% slower; a second session of six rounds gave 0.994 for 1.25 times the memory, with the same four faster (rx-scrabble 1.8%, philosophers 2.2%, finagle-chirper 3.7%, future-genetic 2.2%) and reactors 1.8% slower. With `-Xms512m` the time is the same, 0.990, in 1.64 times the memory, and scala-stm-bench7 is 7.8% slower. Neither is the default, and `-XX:SerialGCMinDistance`, below, is the better trade: 30 ms gave 0.99 of the time for 1.11 times the memory. On rx-scrabble the reason is the same for both: Oracle's binary keeps a young generation of 108 MB, which holds what an iteration allocates, and this tree's policy keeps 55 MB from what it costs in memory, so each iteration has a young collection in it.
akka-uct can hang, one dispatcher thread spinning and the others parked, about once in two thousand runs. That is akka's own bug ([akka/akka-core#33019](https://github.com/akka/akka-core/issues/33019): a mailbox is submitted to the fork-join pool again while another worker is still taking it), and the benchmark hangs the same way on HotSpot.
To hold a service's memory down, give it an `-Xmx` of about three times what it keeps alive.

google-java-format 2.0.0, which parses with javac and formats in a thread pool, formats the 946 sources of java.base's `java.util`, `java.lang`, and `java.time` in 3.0 to 3.1 s from CrucibleVM's profile-guided binary against 4.7 s from Oracle's, and in 3.8 s against 6.1 to 6.2 s without a profile (eight processors, medians of five in each of two sessions, 2026-10-31; the JVM takes 10.1 to 10.3 s).
Both were recorded on the Swing and AWT sources, and every binary gives the JVM's output.
On one processor the times are 10.6 to 11.3 s against 11.3 to 13.1 s with a profile and 13.7 to 14.3 s against 16.0 to 16.9 s without, in 410 to 500 MB where Oracle's binaries peak at 280 to 350; on eight both peak at about 650 MB.
Half of the lead on eight processors is the parallel young collection: on one collection thread the profile-guided binary takes 3.9 s, in 1.3 to 1.5 GB.
The images are 28.2 and 40.3 MB against Oracle's 27.5 and 33.8.
The application needs, from either builder, `--add-exports` of the six `jdk.compiler` packages its manifest names, `-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,com.sun.tools.javac.resources.javac`, and `-Djava.home=<a JDK>` when it runs, because javac looks for its own installation when it starts.

Closure Compiler v20261028, Google's JavaScript optimizer, compiles three.js 0.187.0's core and module builds with `SIMPLE` optimizations in 1.73 s from CrucibleVM's profile-guided binary against 1.67 s from Oracle's, 4% behind, and 1.67 s against 1.64 s on one processor; without a profile CrucibleVM is 8% ahead, 2.00 s against 2.17 s (medians of seven, 2026-11-01, every binary giving the JVM's output; the JVM takes 4.7 s).
A binary rebuilt from the same profile is identical, so the gap is not build variation.
The gap is the collector, not the code: with a young generation of 2 GB, so that neither binary collects, they take 1.889 s and 1.883 s.
In the default run CrucibleVM's young generation stays at the size it starts with, about 53 MB, while Oracle's grows to 85 to 95 MB, so CrucibleVM makes 12 young collections where Oracle makes 5, with 265 ms of pauses against 214.
The policy grows the young generation only while collections are under 20 ms apart or take more than half the time, and here they are 150 ms apart and take a sixth of it, so the starting size decides: the default starting heap of 128 MB gives a young generation of 64 MB.
With `-Xms192m` CrucibleVM takes 1.66 s against Oracle's 1.67 s and peaks at 148 MB against 167.
It is not the default because longer runs gain nothing from it: on the fourteen Renaissance benchmarks it changes the time by less than 1% and raises peak memory by 15% (geometric means, three rounds, 2026-11-01).
For a short batch program that allocates a lot, try `-Xms192m`. `-Xmn` sets only the most the young generation may grow to, so `-Xmn128m` changes nothing here.
Without a profile CrucibleVM's binary peaks at 159 MB against Oracle's 190.
The tool ships no native-image metadata; it comes from a run under the tracing agent.

The Helidon SE 4.5.6 quickstart, a JSON greeting service built with Helidon's own native build, answers 142,800 requests a second on `/greet/Joe` from CrucibleVM's profile-guided binary, against 97,100 from Oracle's binary without a profile, 106,700 from CrucibleVM's without one, and 129,500 from the JVM (three rounds of 30 s, 100 connections, the service on four processors and the load on four others, 2026-11-01).
CrucibleVM's binaries peak at 88 and 95 MB against Oracle's 114 to 121.
Oracle's profile-guided binary could not be built: its builder crashed in both attempts while building the instrumented image (the HotSpot running the builder fails in JFR's class retransformation).

The rest of this section is from GraalVM 25.3, over twelve benchmarks.
With the heap of each capped at the memory Oracle's binary used on it, the geometric mean was 0.958.
On rx-scrabble what is left is the compiled program: Oracle's builder compiles the loop every pipeline goes through once for each of them. On scrabble and scala-stm-bench7 it is the collector.
These figures are from one machine with six processors, three rounds of each benchmark, and the samples from the same machine, eleven runs each.
Oracle's image depends on how long a run it was recorded on, in either direction, and its figures are the better of a short and a long recording; CrucibleVM's runs within 1% from either.
The two services are built by their frameworks' own native builds, recorded under the load they are timed with, with the service on four processors and the load on four others; PetClinic also answers its page `/` 8% faster, in 172 MB of memory where Oracle's binary has 390.

The gain from the profile is as large as Oracle's or larger on most of these. Where CrucibleVM is
behind, the two compilers already differ by about that much without any profile, and on the
programs that allocate most the difference is allocation and garbage collection rather than the
optimizer. The details, and everything that was tried and did not work, are in `docs/issues/` and
`crucible/ROADMAP.md`.

The serial collector's own policy accepts half of the time going to collection before it grows the
young generation. CrucibleVM asks for a twentieth (`-XX:SerialGCTimeRatio=19`) and lets the young
generation grow to 256 MB at most (`-XX:SerialGCYoungLimit=256`, in megabytes; 0 removes the limit,
and `-Xmn` or `-XX:MaximumYoungGenerationSizePercent` replaces it). Without the limit, ratio 19 grows
the young generation far: over the fourteen, on eight processors, it runs 10% faster than ratio 1 and
peaks at 2.2 times the memory, akka-uct at 6.6 GB and scrabble at 1.3. With it, measured on 2026-11-11,
three rounds, the fourteen run 2.6% faster than at ratio 1 for 2% more memory in all (1.21 times by
geometric mean): scala-stm-bench7 18% faster in the same memory, par-mnemonics and fj-kmeans 7%,
finagle-chirper 5%, and akka-uct 11% slower in 0.63 of its memory. With a profile they run 1.8% faster
for 8% more memory in all, 0.821 of Oracle PGO's time in 0.88 of its memory. Under load the Quarkus
application of Quarkus's Spring comparison answers 15,996 requests a second in 110 MB, where it answered
14,501 in 81 and Oracle's binary answers 15,062 in 159, and its Spring Boot application 5,594 in 126 MB, where
it answered 5,227 in 104 and Oracle's 4,469 in 197; the time to the first request and the memory after it do not change. On one collector
thread the fourteen run 1.6% faster for 1.22 times the memory by geometric mean, akka-uct 13% slower in a
third of its memory. `-XX:SerialGCTimeRatio=1 -XX:SerialGCYoungLimit=0` restores the policy's own
behavior; a larger limit buys akka-uct back, 384 MB making it 2% faster than at ratio 1 for 23% more
memory over the fourteen.

If your program, like a benchmark harness, drops everything it allocated at intervals, try
`-XX:SerialGCMinDistance=50` at run time. The adaptive policy grows the young generation only while
young collections come closer than 20 ms apart (HotSpot uses 100), and this raises that to 50 ms, so
the young generation can hold what the program allocates between those intervals. It brought
rx-scrabble level with Oracle's binary and scala-stm-bench7 1% further ahead, but rx-scrabble then
peaked at 153 MB and not 102, and scrabble at 722 MB and not 310, so measure it; the default is unchanged.
Measured on 2026-10-25 over the fourteen, three rounds, against 20 ms: 30 ms runs 1% faster for 11% more
memory in all, 50 ms 3.3% faster for a third more, 75 ms 3.9% for two thirds more, and 100 ms 4.3% for
86% more. The gain is fewer young collections an iteration and flattens past 50 ms, where par-mnemonics
runs 11% faster, reactors 6%, mnemonics and fj-kmeans 4%, and philosophers, future-genetic and scrabble
peak at two to three times their memory, above Oracle's binary where they were below it. On the Quarkus
service under load, 30 ms answers 3% more requests a second in 90 MB and not 86, 50 ms 8% more in 106 MB,
75 ms 10% in 125 and 100 ms 11% in 145, where Oracle's binary answers 3% more than 20 ms in 140 to 170 MB;
Spring PetClinic is unchanged at every value.
On the tree of 2026-11-02, with the parallel young collection, four rounds on 2026-11-03: 30 ms runs 1.0% faster for 13% more memory, and 50 ms 2.5% faster for 49% more; at 50 ms mnemonics and par-mnemonics run 9% faster, fj-kmeans, finagle-chirper and reactors 4%, and scala-stm-bench7 3% and akka-uct 2% slower, while scrabble peaks at 740 MB and reactors at 1,223.

The policy shrinks the young generation for memory only while next to nothing is promoted, so it keeps
the size it starts at: a quarter of `-Xms` when that is given, and a small one otherwise. On Spring
PetClinic under load with `-Xmx512m -Xms512m` it stays at 128 MB and the process holds 240 MB, where
Oracle's binary holds 200; without `-Xms` it settles at 20 MB, 129 MB in all, and answers 8% fewer
requests. `-XX:+SerialGCShrinkWhilePromoting` lets it shrink while objects are promoted too, as far as the
time ratio and the minimum distance allow, so that with and without `-Xms` it ends at the same size.
For a service with a capped heap, use it at the default time ratio of 19: measured on 2026-10-29, two
rounds, `-Xmx512m`, Spring PetClinic answers 5,490 to 5,520 requests a second in 142 to 149 MB, with or
without `-Xms` (Oracle's binary 4,460 in 198 to 204 MB, the default 5,690 to 5,800 in 237 to 242), and
the Quarkus quickstart 15,760 to 15,940 in 113 to 118 MB (Oracle's 15,000 in 150 to 167, the default
14,450 to 14,640 in 86 to 88). Without a cap and without the young-generation limit, ratio 19 grows the young generation far: over the fourteen,
on eight processors, it runs 10% faster than the default and peaks at 2.2 times its memory, akka-uct at
6.6 GB and scrabble at 1.3, with or without the shrinking, which changes nothing there. Under `-Xmx1g`
the two together run the fourteen 0.6% faster than the default under the same cap, for 36% more memory, about
Oracle's: the gain is a service's, under load, and the shrinking stays off by default.

Without a profile the picture under load is different, and worth knowing before choosing (2026-12-10, Spring PetClinic, `-Xmx512m -Xms512m`, 90 s of load, peak resident memory): the default image answers 4,150 requests a second and peaks at 324 MB, Oracle's default binary 3,050 in 283, and the profiled image 5,750 in 241. The 80 MB above Oracle's are 30 MB of machine code, because the image without a profile carries 159 MB of it against Oracle's 101 (the profiled one 48, its cold code compiled for size), and the rest is the young generation, which grows to 128 MB at startup and stays there while the service promotes, where Oracle's settles at 88. Each part is a trade: `-XX:+SerialGCShrinkWhilePromoting -XX:SerialGCMinDistance=150` takes the young generation to 62 MB and the process to 246 MB for 1.2% fewer requests (without the distance floor it goes to 39 MB and 212 MB for 3.5% fewer, with three times the collections); `-O2` leaves 78 MB of code resident instead of 90 for 4% fewer requests, and `-O2 -H:TuneInlinerExploration=0 -H:TypicalGraphSize=450`, Oracle's own inliner budget, 63 MB (Oracle's 61) for 11% fewer. A profile is the better answer on both counts: 15 MB of code resident and 88% more requests than Oracle's binary in 42 MB less. With the code laid out in startup order (the default since 2026-12-14; 2026-12-13, the Spring fruits service, the same setting) the code part is gone: 55 MB of machine code resident against Oracle's 58 and the image heap level, and what the process holds above Oracle's 225 MB under load (275, 39% more requests) is the young generation alone, 128 MB against 85, since the policy runs 282 young and 4 complete collections in the 95 s where Oracle's runs 477 and 100. `-Xmn88m` caps it at Oracle's: the process then holds 186 to 213 MB, less than Oracle's binary, for 3% fewer requests, still 34% more than Oracle's.

The adaptive policy collected the old generation only when it reached its capacity, and `-Xms` sets
that capacity to nearly the whole heap from the start, so a service under load kept what it promoted
until the heap was full: Spring PetClinic under load held 311 MB where Oracle's binary holds 200, with
no complete collection in 90 s. Since 2026-10-25 the collector collects completely once the old
generation holds twice what the last complete collection kept, 16 MB at the least, and PetClinic holds
240 to 280 MB and answers 1% more requests; Quarkus is unchanged. On the fourteen Renaissance
benchmarks it costs 1% over all against the policy as it was: par-mnemonics runs 3 to 6% slower,
mnemonics 1 to 3%, and reactors within 3% either way between sessions, and the two mnemonics peak at
about 165 and 203 MB and not 195 and 253. mnemonics runs in one of two modes, about 1,500 and 1,700 ms,
in either setting; the mode goes with the eden size the policy chooses, and a comparison of few runs can
show a 10% difference that is only which mode each run landed in.
`-XX:SerialGCOldGrowthFactor=<n>` sets the multiple at run time, and 0 waits for the capacity as before.
When a young collection promotes beyond the old generation's capacity and the last complete collection
kept more than three quarters of it, the live data is growing, and collecting the whole heap again
reclaims little; since 2026-11-24 the collector grows the old generation to what that data asks for
instead, and the next complete collection comes at the growth factor. A program whose live set grows to
1.9 GB, Apache Avro encoding 600,000 records, collects completely twice instead of six times and runs 20%
faster; Checkstyle runs 8% faster and PMD 3%. The fourteen Renaissance benchmarks and the two services are
level in time; reactors peaks in 13% more memory and Spring Boot in 10 MB more.
`-XX:-SerialGCExpandOldForLive` turns the rule off.
After a complete collection the growth rule waits until the program has run fifty times that collection's
pause before it asks for another, which bounds what the rule can cost a program that promotes much to a
fiftieth of its time. A short program promotes its garbage during that quiet period and keeps it: Apache
POI's and PMD's old generation held 200 MB where Oracle's binaries, which collect completely 36 and 19
times to our 5, keep 30 to 60. Since 2026-12-13 the rule goes through the quiet period once the old
generation holds 64 MB more than the last complete collection kept (`-XX:SerialGCOldGarbageLimit=<MB>`,
0 to wait out the period), and `-XX:SerialGCOldGrowthRunToPauseRatio=<n>` sets the fifty. With it POI
peaks at 298 MB and not 418 in the same time, and PMD at 466 and not 530 for 2 to 5% of its time (Oracle's
142 and 347 in 25% and 36% more time; on the 21 real programs rebuilt with the default, PMD 0.748 of
Oracle's time and not 0.710, POI 0.825 and not 0.807, the 21 together 0.875 and not 0.871); the fourteen Renaissance benchmarks run as before with a profile and within 0.4% without,
akka-uct in 848 MB and not 1,023 and reactors in 948 and not 1,167; Quarkus, Spring and PetClinic under load
answer as many requests in the same memory, their old generations never holding that much garbage. What
remains of the five programs' memory above Oracle's is the young generation, grown for throughput toward
its 256 MB limit where Oracle's stays near 75 MB; a lower `-XX:SerialGCYoungLimit` buys that memory back at
a price (same session, three rounds, eight processors, time and peak memory): at 192 MB Jackson and H2 run
as fast or faster in 202 and not 267 MB and 393 and not 447, POI 5% slower in 256 and PMD 8% in 399; at 96 MB
all five sit at about Oracle's memory, POI 170, Jackson 141, PMD 343, H2 345, and still run 9 to 15% faster
than its binaries; Lucene never grows its young generation past 71 MB and does not move. On the fourteen
Renaissance benchmarks 192 MB costs 1.1% over all, scrabble 16%, for 8% less memory, so the limit stays at 256.

The collector scans the young generation on several threads (build with `-H:-ParallelYoungCollection` to keep it on one), and `-XX:ParallelYoungCollectionThreads=<n>` sets how many at run time, the thread that runs the collection included (the default is the processors the program may use, which in a container is its limit, up to 9; with one processor, collections stay serial).
Programs that spend much of their time in young collections on several threads of their own gain the most: on eight processors, with a profile, akka-uct runs 15% faster than on one thread and peaks at 1.2 GB and not 1.9, scala-stm-bench7 and reactors 12% faster, and scrabble 7%.
The fourteen Renaissance benchmarks run 3.6% faster on eight processors (geometric mean; scala-kmeans, the one that loses most, 1.6% slower) and level on two, and the Quarkus and Spring services answer as many requests in the same memory.

An object that survives a young collection is copied to a survivor space and promoted at the next collection it survives.
The community edition's policy copies it seven times first, and more on a program that allocates a lot.
Where most of what survives one collection survives the next as well, and there is a lot of it, even the one copy is wasted, and the collector promotes straight from eden for as long as that lasts.
It checks again at intervals and goes back when the program changes.
Against the community edition's policy, reactors gains 13%, mnemonics 10%, scala-stm-bench7 9%, and par-mnemonics 4%, and reactors goes from behind Oracle's binary to level with it.
To fix the number of collections an object survives before it is promoted, use `-XX:SerialGCTenuringThreshold=<n>`.
At 0, a program whose objects live for a collection or two loses a lot (fj-kmeans 40%), which is why the default looks before it chooses.
`-XX:SerialGCTenuringThreshold=-1` gives the community edition's policy back.
If your program keeps its objects for a couple of collections and then drops them, try `-XX:SerialGCTenuringThreshold=-3`, which chooses among two, one, and zero: it keeps such a program at two, and GameOfLife runs 7% faster with it, because what is promoted early fills the old generation and that is collected five times in a run and not twice.
On the twelve Renaissance benchmarks it is level with the default but for rx-scrabble, which is 1% slower.
`-XX:+VerboseGC` prints the tenuring age in use at each collection, which is the threshold plus one.
See `docs/issues/2026-09-27-the-collector-copied-what-it-was-going-to-promote-anyway.md`.
The old generation is collected by copying, as it is in Oracle's binaries, where the community edition compacts it in place.
A complete collection takes about two thirds of the time: 386 ms on akka-uct against 533.
With the heap capped at the memory Oracle's binary uses, the twelve Renaissance benchmarks are 2 to 4% ahead of it copying and level compacting, and compacting is where scala-stm-bench7 falls off a cliff, 54% behind at 352 MB.
A program that kept 2 GB alive ran 21% faster copying and peaked at 5.5 GB where compacting peaks at 4.2 GB.
If memory is what limits your program, build with `-H:+CompactingOldGen`.
See `docs/issues/2026-09-28-what-the-old-generation-is-collected-with.md`.

`-XX:InitialCollectionPolicy=Adaptive` and `BySpaceAndTime` are the older ways to the
same end and are as mixed. See `docs/issues/2026-09-21-the-collector-was-told-half-the-time-is-fine.md`.

## Options

All are `-H:` options and need `-H:+UnlockExperimentalVMOptions`.

| option | default | |
| --- | --- | --- |
| `CrucibleInstrument` | off | build an image that records a profile |
| `CrucibleProfile=<file>` | | build with a profile |
| `CrucibleRecordStartupOrder` | off | also record the order methods were first entered in, for `CrucibleCodeLayoutByStartup` and for the startup order `adopt-profile.py` folds into the library profile; costs a call at every method entry, so give it to the recording image only |
| `CrucibleMaxContextDepth` | 8 | inlining frames recorded with each counter. A call inside shared code, a stream's machinery say, goes to one place from each caller and to many over all of them, and only the frames above it tell those apart; 1 records the innermost frame only, for a recording image a fifth smaller |
| `CrucibleContextMinimumCount` | 1000 | a recorded context stands in for the call site's pooled record only if it was seen this often |
| `OptionalIdentityHashCodes` | on | give an object room for its identity hash code only once it is asked for, as Oracle GraalVM does; every array is 8 bytes smaller. Not a Crucible option: it is the tree's, and it needs no unlocking |
| `InlineExactArraycopy` | on | an `arraycopy` between arrays of a known type checks its bounds inline and copies short arrays inline, instead of going through one generic call that works the types out at run time. Also the tree's, no profile needed |
| `CrucibleRecordBranchesWithProbes` | on | in a recording image, mark every branch before inlining and count it after, so that a branch the compiler decides where its method was inlined is still counted there; off, branches are counted in the finished graph, and a calling context can have one side of a branch only |
| `CrucibleRecordUninterruptible` | on | count branches in uninterruptible code too, which is where the garbage collector is |
| `CrucibleRecordKeepsCallsVirtual` | on | in a recording image, leave a call with several possible receivers a call; off, the image inlines as an optimized one does |
| `CrucibleContextClones` | on | with sampled stacks, compile a method again for a caller it spends time under |
| `CrucibleMinimumSamplesAtCall` | 32 | fewest samples under a call for the sampled stacks to be believed about where it goes |
| `CrucibleSampledTargetsOutsideCopies` | off | with sampled stacks, also tell the inliner where calls go in methods compiled for everyone, not only in copies made for one caller |
| `CrucibleHotInliningBudget` | on with stacks | give hot methods and copies the inlining budget Oracle's builder gives a hot unit |
| `CrucibleSampledCountedFallback` | on | in a copy, answer a call the stacks caught too seldom from the counted receivers along the same path |
| `IPEAFrequency`, `IPEAMaxForce` | 1 and 4 with a profile, 3 and 2 without | how often the inliner runs its interprocedural escape analysis, in rounds, and how many times it forces one where inlining would otherwise stop. The profile makes the inliner expand deeper, and a callee it then leaves out as over budget can hide an allocation that is dead in the caller: PMD's profiled image collected 142 times against 66 until the analysis ran every round, and took 3.3 s against 5.0 and Oracle's 4.5; the fourteen Renaissance benchmarks run in 0.989 of the time, scrabble and scala-kmeans 12% faster, finagle-chirper 4 to 6% slower, the services level. Without a profile the same values cost the services 1 to 2% and a seventh more build time. Not Crucible options |
| `CrucibleSinkAfterDuplication` | on with a profile | after control flow duplication (`-H:+OptDuplication`), copy arithmetic only rarely run blocks use into each of them |
| `CrucibleProfiledMonitorSlots` | on | with a profile that lists the types the run locked (one recorded by this version does), leave the monitor slot, eight bytes an object, out of the types the run used and never locked; they are still locked correctly, through a table, slowly, so record a workload that locks what production locks |
| `CrucibleAnalysisMonitorSlots` | on | give a monitor slot to every type the analysis finds possibly locked, which is close to every type; off, only the types that must have one get it |
| `GreyScanPrefetchAhead` | 8 | while a collection visits the references of a copied object, prefetch what the reference this many slots on points to. Not a Crucible option |
| `GreyScanPrefetchNextObject` | on | and prefetch the referents of the next copied object. Not a Crucible option |
| `GreyScanPrefetchMinCopiedKB` | 1024 | prefetch only in a collection after a young collection that copied this much, or once it has itself; 0 always. Not a Crucible option |
| `GreyScanPrefetchTrialChunks` | 8, at run time | a complete collection scans its first chunks of copied objects alternately without and with the prefetch, this many in all, and keeps the faster way; 0 prefetches as a young collection does. A tree copied in the order it was built scans 8% faster without the prefetch, a cross-linked graph 15% faster with it. Not a Crucible option |
| `GreyScanPrefetchRetrialChunks` | 32, at run time | after the trial, scan this many chunks the way it chose and then try both again, since a graph's nodes are often reached through a list first and their cross-links later; 0 keeps the first choice. Not a Crucible option |
| `GreyScanPrefetchQueue` | 0 | instead, visit each reference this many later with its referent prefetched; faster where collections copy a lot, slower elsewhere. Not a Crucible option |
| `LargeArrayThreshold` | the most an aligned chunk takes | the size from which an array gets a chunk of its own; was 128 KB. Not a Crucible option |
| `OptDeDuplication` | off | upstream's de-duplication of equal code before a merge, new in GraalVM 25.5 and on there; in 25.6.5.1 a canonicalization it runs crashed one build (Commons Compress without a profile) on a value the phase otherwise expects to be missing, and it only reduces code size, so CrucibleVM leaves it off unless given. Not a Crucible option |
| `OptDuplication` | on | control flow duplication, new in GraalVM 25.4; with a profile it can put a value computed on a rarely taken path on every path, which `CrucibleSinkAfterDuplication` undoes. Not a Crucible option |
| `LoopHeaderAlignment` | 32 with a profile, else 16 | align every loop header to 32 bytes, as upstream aligns only a header the block before it does not fall into, and 16 the rest. On processors with the Intel jump-conditional-code erratum the assembler pads a fused compare-and-branch that would cross a 32-byte line, so where a loop's body lands decides whether its hot path carries padding: BenchPGO's loop, entered from its peeled first iteration, ran two nops an iteration and 10% behind Oracle's binary, and at 32 is 3% ahead; the fourteen Renaissance benchmarks, the Quarkus quickstart and PetClinic are level. Without a profile the same alignment pads other loops instead (BranchBench 2%, PetClinic's front page 1.5-3% slower), so 16 stays. Not a Crucible option |
| `InvertMultiEndLoops` | on with a profile, else off | let loop inversion take a loop with several back edges, as upstream's policy refuses; inversion moves the test to the loop's end, one jump an iteration instead of two. A loop whose body ends in an if-else, as the hot loops of BenchPGO and BranchBench do, has two back edges and stayed as it was, where Oracle's binary inverts it. BenchPGO 5% faster, BranchBench and JsonBench 1-2%, the fourteen Renaissance benchmarks 0.9% together (scrabble 2%, scala-stm-bench7 1.5%, none slower beyond its noise), images the same size. Not measured without a profile. Not a Crucible option |
| `FrequentBlockFraction` | 0.1 with a profile, else 0 | mark every block that runs at least this fraction as often as the compilation's hottest as frequent; the scheduler then copies a shared expression out of such a block onto its rare paths even at a small loss (`FrequentBlockSplitLoss`, default 0.5 of the block's frequency), unless a copy would land on a second hot path or in a loop exit. A value computed in a hot loop and used on several rare paths out of it is live across the whole loop, and when a rare path needs its register the allocator stores it at its definition, in the loop, every iteration; copied onto the rare paths it is live across none of them. BranchBench stored three such values an iteration and runs 9% faster without them; ArrayBench, BenchPGO, GameOfLife, JsonBench, the Quarkus quickstart and PetClinic level; the fourteen Renaissance benchmarks 0.5% faster together, none slower beyond its noise; the samples' images the same size, the services' and three of the fourteen 64 KB larger. Without a profile the frequencies are estimates and it is not measured. Not a Crucible option |
| `CrucibleLoopRangeSplit` | on | split hot loops around checks that never fail |
| `CrucibleColdCodeSize` | on | keep cold methods from inlining |
| `CrucibleWarmMaximumWorkShare` | 0.01 | the methods that ran but did the least, neither cold nor hot, adding up to at most this share of the recorded work both by their own compilation and wherever the recording image inlined them, are warm and compiled with the options below. Methods entered 31 to 100,000 times took 2.6 and 1.6 times the code of Oracle GraalVM's, because every method that ran got the inlining budget of the hot ones; with the warm tier the images of the twenty-one programs are 3% smaller (JavaParser 10%, Checkstyle 6%, PMD and POI 4%), the fourteen Renaissance benchmarks 3% (the two Finagle services and akka-uct 6%), the Quarkus, Spring and PetClinic services 4 to 5%, all at the same time. A rule by single shares (every method under a ten-thousandth of the work warm) cost the Finagle services and the Quarkus and Spring services 3 to 4%: a server spreads its work over thousands of methods that each did little, and the rule took most of its hot code for warm; the cumulative rule leaves them at the full settings |
| `CrucibleWarmMethodOptions` | `TypicalGraphSize=450` | compiler options for warm methods only, as `Name=value:Name=value`; the default is the community edition's inlining budget, where every other method of a profiled image gets 3250 nodes |
| `CrucibleColdOptimizeForSize` | on | compile cold methods with the settings of `-Os`: the image of a Quarkus service 11% smaller, of Spring PetClinic 12%, of a Renaissance benchmark or a sample 7 to 10%, at the same speed on all nineteen |
| `CrucibleColdMonitorCalls` | on | in cold methods, enter and leave monitors through a call. The fast paths otherwise inlined at every exit of a synchronized method were a third of the code a profiled image had over Oracle GraalVM's: Log4j's `PKCS12KeyStore.engineLoad`, never run, has 92 exits and was 17.0 KB against Oracle's 6.0, now 7.2; its code section 12.04 MB and not 12.73 (Oracle 10.03). The 21 programs' images are 1.4% smaller (Log4j and H2 2.5%, Tika 2.1%) in the same time; built off and on from one tree, YAML, JavaParser, POI, H2 and Log4j are 1.1 to 2.6% smaller at 1.004 of the time over five rounds, the fourteen 1.1% smaller at 0.997 (2026-12-22) |
| `CrucibleBarrierFreeConstantStores` | on | no write barrier after a store whose value is an object of the image heap, which no collection moves or frees. Our images carried twice Oracle's barrier tests (357,000 against 174,000 over the twenty-one programs), a quarter of ours right after the store of a constant; with the rule the images of three programs went from 175,000 to 127,000 (Oracle 83,000), the images of seven programs are 0.5% smaller, the fourteen Renaissance benchmarks 0.4%, at the same time |
| `CrucibleColdMaximumCalls` | 30 | a method entered at most this often, with next to none of the recorded work and not under the sampled stacks where the work runs, counts as cold; was 3, then 100 until 2026-12-08. With the next two options, the code section of the fourteen Renaissance benchmarks is 12% smaller at the same speed, and a Quarkus or Spring service uses 4 to 9 MB less memory after it starts, about 1 ms later. At 100, a program that runs as many short processes lost what each process does once, such as reading a font, to cold code: PDFBox's twenty conversions ran 18% slower with its profile than without; at 30 PDFBox runs 10% faster, ahead of Oracle's profiled binary, for images 1 to 2% larger, services 1 MB more memory after they start, and scala-kmeans 4% slower, still 14% ahead of Oracle's profiled binary (item AP). Raised to 1000 calls with `CrucibleColdMaximumWorkShare` at 0.0005 (2026-12-22), the 21 images were 2.5% smaller at the same output, Tika's 2.2%, but PDFBox ran 14% slower, ANTLR 4% and JavaParser 2%, so both stay |
| `CrucibleColdMaximumCallsInRuntime` | 3 | in the runtime itself (`com.oracle.svm.*`), a method entered more often than this is not cold however few calls that is. Starting and ending a thread is entered once a thread, and compiling it cold cost philosophers 5%, which starts a thread for every philosopher in every iteration |
| `CrucibleColdInlineMaximumBytecodes` | 0 | largest callee a cold method still inlines; was 12. With the two options above, the code section of a Quarkus service is 18% smaller than before and 5% smaller than Oracle's, of a Spring service 18% and 9% |
| `CrucibleColdThrowFactories` | on | in a method the recording never ran, `throw new X(arguments)` calls one shared factory method per constructor that allocates, constructs and throws, as Oracle GraalVM's images do, instead of building the exception in place: an allocation call, the constructor's stores, the stack-trace fill, the message store and the throw, some seventy bytes a site against fifteen. PMD has 10,364 such sites in 7,992 never-run methods, Tika 12,366; the six real programs' code areas are 1.1 to 2.3% smaller (PMD 42.81 against 43.57 MiB, PDFBox 9.62 against 9.85), the fourteen Renaissance benchmarks' 1.7 to 2.5%, outputs and times the same; the factory's frame is internal, so a stack trace reads as the JVM's |
| `CrucibleDominatedClassInitChecks` | on | removes a class-initialization check that another check of the same class already made on every path to it, after inlining and again before the checks are lowered: the community edition drops a check only where an enclosing frame's class implies it, so a method that touches a class's statics in a hundred statements checked the class a hundred times and reloaded the statics after each. PMD's image is 2.5% smaller (19,255 checks, 41.75 against 42.81 MiB on top of the throw factories), PDFBox's and Checkstyle's 0.7%, the fourteen Renaissance benchmarks' 0.2 to 1.2%, outputs and times the same |
| `CrucibleLukewarmSiteShare` | 0.00001 | a call site the recording reached fewer times than this share of all its calls (the method's entries times the site's frequency in it) inlines only callees up to the next option: a wrapper entered a few thousand times keeps a call to the worker it shares with the rest of the program, as Oracle GraalVM's image does (`ConcurrentHashMap.put` 44 bytes where it was 4.4 KB). The code areas of the real programs are 3 to 9% smaller than the warm tier's alone (PDFBox 9.5 against 10.4 MiB, JavaParser 6.0 against 6.5, ANTLR 7.3 against 7.7, POI 9.2 against 9.5, Checkstyle 16.8 against 17.4, PMD 43.6 against 44.8; 222 against 228 MB of code over the twenty-one programs, Oracle GraalVM's 194), the fourteen Renaissance images up to 3%, Quarkus, Spring and PetClinic's code 1%; the fourteen run at 0.998 and 1.003 of their time in two sessions, scala-doku 9% faster, finagle-chirper 6%, JavaParser 3 to 5% slower, reactors 3 to 4% (a noisy program, 1.01 to 1.07 over six sessions), the other programs and the three services level |
| `CrucibleLukewarmInlineMaximumBytecodes` | 30 | largest callee a seldom-reached call site still inlines. The helpers of 51 to 60 bytecodes cut both ways: inlined (60), JavaParser is 3% faster (`EqualsVisitor.nodeEquals`, `String.equals`, `ArrayList.grow`) and scala-doku 9% slower (`BoxesRunTime.equals2`, `Set$SetNIterator.next`, `ArrayIterator.next`, `String.hashCode` in `Solver.solve`); at 30 scala-doku is level with Oracle GraalVM and JavaParser 11% ahead of it instead of 14% |
| `CrucibleLukewarmCalleeShare` | 0.01 | a call site that accounts for at least this share of its callee's recorded calls inlines it whatever the site's own count: a method entered thirty-six times that calls the loop over the whole data set is where that loop belongs, with its closure known. Without it the site rule cost scala-kmeans and JavaParser 21% |
| `CrucibleCodeLayout` | on | order the code section by call count |
| `CrucibleAdoptedStartupLayout` | on | without a profile, put the methods of the class library and the frameworks that the recordings built into the builder entered at startup first, in that order, and the rest after them by name, so that a startup touches fewer 64 KB blocks of code: the Quarkus service keeps 20 MB less resident after its first request (64 MB, under Oracle's 70), answers it 10% sooner and serves 2% more requests a second; the Spring fruits service 34 MB less (158 MB) and 2% more; Spring PetClinic 45 MB less (167 MB) and 4% more |
| `CrucibleHotMethodsAtFullSettings` | on | below `-O3`, compile hot methods as `-O3` would |
| `CrucibleMinimumReceiverShare` | 0.01 | least share of a call site's calls for a receiver type to get its own test and inlined body |
| `CrucibleTypeGuard` | by level | guard a biased virtual call before inlining; on at `-O2` and below |
| `CrucibleProfileDiagnostics` | off | say what was passed over and why |
| `CrucibleProfileTrace=<substring>` | | report every profile lookup whose context contains the substring, and print the inliner's call tree for the methods that match: every call it looked at, inlined or not, and why not |
| `PartialUnrollSinkBranches` | off | let the partial unroller take a hot counted loop whose only branches go into throws or other dead ends. zxing −2% with a profile; level everywhere else measured |
| `PartialUnrollSinkBranchesReport` | off | print each loop the option would unroll, without unrolling it |
| `CodeInfoIndexGranularity` | 256 | an upstream option: the distance in bytes between the entries of the index that a stack walk or a stack-trace decode starts from. Decoding an exception's trace scans from the entry, so 64 makes `getStackTrace` 32% faster for an image 6% larger; creating the exception does not change. Worth it for a program that prints or inspects many traces, such as a logger capturing locations |
| `CodeInfoLookupCache` | on | keep the code metadata of the image's return addresses looked up last, 1,024 entries in 32 KB, in front of the decoder: a stack walk, which every exception and every collection's root scan is, meets the same return addresses again and again. A 40-frame walk 1,160 ns to 680 against Oracle's 430, `new Exception` at ten frames 472 to 303 against 230, `Thread.getStackTrace` ahead of Oracle. `-H:-CodeInfoLookupCache` turns it off |
| `CrucibleDirectZlib` | on | call the linked zlib directly from `Inflater`, `Deflater`, `CRC32` and `Adler32` on the arrays' memory instead of through JNI, which enters and leaves the isolate and pins the arrays on every call; a stream read or written a byte at a time pays that per byte (Tika 41 to 16 s). |

## Building CrucibleVM

    source crucible/env.sh          # mx and a labs JDK 25
    cd substratevm && mx build      # first build: 20 to 60 minutes
    mx crucible-e2e                 # records, rebuilds and checks that the profile was applied
    mx unittest ProfileKeyTest CrucibleProfileWriterTest CounterSlotAllocatorTest CrucibleProfileParserTest

## Layout

CrucibleVM's code is in `com.oracle.svm.core.crucible` and `com.oracle.svm.hosted.crucible.*`, and
everything that is not Java is under `crucible/`. It reaches the compiler through extension points
upstream already has. Where one was missing, the change to upstream is a few lines in a commit of
its own, so that rebasing onto a new upstream stays simple: a public constructor for the priority
inliner, a guard in the code layout feature, a way to mark a loop simple again after
`insertPrePostLoops`, the inlining provider deciding how rare a receiver may be, and the
`mx crucible-e2e` command.
