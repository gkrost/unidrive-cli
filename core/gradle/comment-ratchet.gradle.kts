// Comment ratchet (gkrost/universal-drive-core#1269): the comment lines of a module may not grow.
//
//   commentRatchet        the gate task (`check` depends on it). Fails when
//                           - a module's comment lines exceed its baseline value,
//                           - a module with comments is not in the baseline (a new module is a new entry, recorded
//                             deliberately),
//                           - with -PcommentRatchetBase=<git ref>: a baseline value is higher than the ref's
//                             (the baseline only goes down; a PR that raises it shows up here).
//                         A module under its baseline passes and says so: lower the baseline with commentRatchetLower.
//   commentRatchetLower   rewrites config/comment-ratchet/baseline.txt DOWN only: lowers every value that shrank,
//                         never raises or adds one.
//   commentRatchetRecord  seeds the baseline: adds the modules it lacks at their current count, keeps the smaller of
//                         a recorded and the current value.
//
// The count is `scripts/dev/strip-kotlin-comments.py --stats core`: the physical lines of a module's main sources that
// a // or /* */ comment touches (see the script). A cleanup PR that removes comments lowers it; the policy is
// docs/audits/comment-density.md. Needs python3 (python on Windows) on the PATH, as the CI runners have.
val commentRatchetBaseline = layout.projectDirectory.file("config/comment-ratchet/baseline.txt").asFile
val commentRatchetScript = rootDir.parentFile.resolve("scripts/dev/strip-kotlin-comments.py")

fun commentRatchetParse(text: String): Map<String, Int> =
    text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.associate {
        val at = it.lastIndexOf(' ')
        it.substring(0, at).trim() to it.substring(at + 1).toInt()
    }.toSortedMap()

fun commentRatchetMeasure(): Map<String, Int> {
    val candidates = listOf(listOf("python3"), listOf("python"), listOf("py", "-3"))
    for (python in candidates) {
        val proc =
            try {
                ProcessBuilder(python + listOf("-I", commentRatchetScript.absolutePath, "--stats", projectDir.absolutePath)).start()
            } catch (_: java.io.IOException) {
                continue
            }
        val out = proc.inputStream.bufferedReader().readText()
        val err = proc.errorStream.bufferedReader().readText()
        if (proc.waitFor() == 0) return commentRatchetParse(out)
        // A Windows "python3" App Execution Alias stub exits non-zero without running anything: try the next name.
        logger.info("commentRatchet: ${python.joinToString(" ")} failed: ${err.take(200)}")
    }
    throw GradleException("commentRatchet: no working python3 found (tried python3, python, py -3); the ratchet counts comments with ${commentRatchetScript.name}")
}

fun commentRatchetWrite(values: Map<String, Int>) {
    val header = commentRatchetBaseline.readLines().takeWhile { it.startsWith("#") }
    commentRatchetBaseline.writeText((header + values.toSortedMap().map { "${it.key} ${it.value}" }).joinToString("\n") + "\n")
}

tasks.register("commentRatchet") {
    group = "verification"
    description = "Fails when a module's comment lines grow past config/comment-ratchet/baseline.txt."
    doLast {
        val base = commentRatchetParse(commentRatchetBaseline.readText())
        val now = commentRatchetMeasure()
        val problems = mutableListOf<String>()
        for ((module, count) in now) {
            val recorded = base[module]
            when {
                recorded == null && count > 0 ->
                    problems += "$module has $count comment lines and is not in the baseline: record it deliberately (./gradlew commentRatchetRecord)"
                recorded != null && count > recorded -> problems += "$module grew: $count comment lines, baseline $recorded (+${count - recorded})"
            }
        }
        val baseRef = providers.gradleProperty("commentRatchetBase").orNull
        if (baseRef != null) {
            val rel = commentRatchetBaseline.relativeTo(rootDir.parentFile).invariantSeparatorsPath
            fun git(vararg args: String): Pair<Int, String> {
                val proc = ProcessBuilder(listOf("git") + args).directory(rootDir).redirectErrorStream(true).start()
                val text = proc.inputStream.bufferedReader().readText()
                return proc.waitFor() to text
            }
            // An unresolvable ref or a failed git call is an error, not a missing baseline: only a base commit that resolves
            // and holds no baseline file yet (the commit before the ratchet landed) skips the comparison.
            val (resolved, resolvedText) = git("rev-parse", "--verify", "--quiet", "$baseRef^{commit}")
            if (resolved != 0) {
                problems += "commentRatchetBase '$baseRef' does not resolve to a commit: ${resolvedText.trim().ifEmpty { "git rev-parse failed" }}"
            } else {
                val (present, _) = git("cat-file", "-e", "$baseRef:$rel")
                if (present != 0) {
                    logger.warn("commentRatchet: no baseline at $baseRef (a commit from before the ratchet), comparison skipped")
                } else {
                    val (shown, old) = git("show", "$baseRef:$rel")
                    if (shown != 0) {
                        problems += "git show $baseRef:$rel failed: ${old.trim().take(200)}"
                    } else {
                        val oldMap = commentRatchetParse(old)
                        for ((module, v) in oldMap) {
                            val cur = base[module]
                            if (cur != null && cur > v) problems += "baseline raised for $module: $v at $baseRef, $cur here (the baseline only goes down)"
                        }
                        for (module in base.keys - oldMap.keys) problems += "baseline gained $module (the baseline only goes down)"
                    }
                }
            }
        }
        val shrunk = base.filter { (k, v) -> (now[k] ?: 0) < v }
        if (shrunk.isNotEmpty()) {
            logger.lifecycle(
                "commentRatchet: ${shrunk.size} modules are under their baseline (${shrunk.keys.joinToString(", ")}); " +
                    "run ./gradlew commentRatchetLower and commit config/comment-ratchet/baseline.txt to lock the gain in.",
            )
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Comment ratchet (gkrost/universal-drive-core#1269):\n  " + problems.joinToString("\n  "))
        }
        logger.lifecycle("commentRatchet: ${base.size} baselined modules, none grew.")
    }
}

tasks.register("commentRatchetRecord") {
    group = "verification"
    description = "Seeds config/comment-ratchet/baseline.txt: adds modules it lacks, keeps the smaller of recorded and current."
    doLast {
        val recorded = commentRatchetParse(commentRatchetBaseline.readText())
        val out = commentRatchetMeasure().mapValues { (k, v) -> recorded[k]?.let { minOf(it, v) } ?: v }
        commentRatchetWrite(out)
        logger.lifecycle("commentRatchetRecord: ${out.size} modules.")
    }
}

tasks.register("commentRatchetLower") {
    group = "verification"
    description = "Lowers config/comment-ratchet/baseline.txt to the current counts; never raises or adds an entry."
    doLast {
        val base = commentRatchetParse(commentRatchetBaseline.readText())
        val now = commentRatchetMeasure()
        commentRatchetWrite(base.mapValues { (k, v) -> minOf(v, now[k] ?: v) })
        logger.lifecycle("commentRatchetLower: ${base.size} modules.")
    }
}
