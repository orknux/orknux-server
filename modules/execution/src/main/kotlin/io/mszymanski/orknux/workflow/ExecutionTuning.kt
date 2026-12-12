package io.mszymanski.orknux.workflow

/**
 * A number this module behaves by, which the installation decides. Issue #453.
 *
 * The same arrangement as the connection module's `ConnectionKnob`: the module
 * declares the knob and its default beside the code that reads it, and the
 * application stores, shows and answers it through [ExecutionTuning]. [most]
 * null is no upper bound.
 */
enum class ExecutionKnob(val key: String, val fallback: Int, val least: Int, val most: Int?) {

    /** How many lines one run of a workspace's function may log before the rest are dropped. */
    SCRIPT_LOG_LINES("script.log.lines", 500, 10, null),

    /** The most times one node may do its work in one pass of a run. Issue #661. */
    NODE_REPEATS_MOST("node.repeats.most", 100, 2, null),

    /** The longest timeout a node may be given, in seconds: a day unless the installation says otherwise. */
    NODE_TIMEOUT_MOST_SECONDS("node.timeout.most.seconds", 86_400, 1, null),

    /** The share of the heap large files read into a sandbox or imported into a box may take at once; see GuestMemory. */
    LARGE_FILES_HEAP_PERCENT("large.files.heap.percent", 30, 1, 90),

    /** How long a large read waits for room before it is refused, in seconds. */
    LARGE_FILES_WAIT_SECONDS("large.files.wait.seconds", 30, 0, null),

    /** How long one run of a workspace's function or tool may take, in milliseconds. */
    SCRIPT_TIMEOUT_MILLIS("script.timeout.millis", 30_000, 100, null),

    /** How many statements one run of a workspace's function or tool may execute - what catches a loop that never ends. */
    SCRIPT_STATEMENT_LIMIT("script.statement.limit", 5_000_000, 1_000, null),

    /**
     * The same for a plugin, bigger on purpose: loading a bundle is more work
     * than calling one function. Its time is already Admin Settings' Plugin
     * timeout, which every call passes in.
     */
    PLUGIN_STATEMENT_LIMIT("plugin.statement.limit", 10_000_000, 1_000, null),
}

/** What the installation says each [ExecutionKnob] is; [DEFAULTS] answers the fallbacks. */
fun interface ExecutionTuning {

    fun valueOf(knob: ExecutionKnob): Int

    companion object {
        val DEFAULTS = ExecutionTuning { it.fallback }
    }
}
