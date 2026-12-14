package data.parser.bin

import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.EnvironmentAccess
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.PolyglotException
import org.graalvm.polyglot.ResourceLimits
import org.graalvm.polyglot.Source
import org.graalvm.polyglot.Value

/**
 * Evaluates XDF / BIN axis conversion equations with IEEE-754 binary64 semantics.
 *
 * Almost every automotive calibration equation is pure arithmetic over a single
 * variable (`0.75 * X - 48`, `40 * X`, `(X + 40) / 0.75`, `0.019531 * X+ -50.0`).
 * Those compile once into a small lock-free expression evaluator cached by
 * `(varId, equation)` — bit-for-bit identical to JavaScript `Number` arithmetic
 * without starting or locking GraalJS.
 *
 * Arbitrary JavaScript expressions (`Math.sqrt(X)`, ternaries, bitwise ops, hex
 * literals, etc.) fall back to a tightly sandboxed GraalJS Polyglot context with
 * host/IO/thread/process access disabled and a strict per-call statement limit.
 */
object EquationEvaluator {

    private const val MAX_CACHE_ENTRIES = 4096
    private const val MAX_EQUATION_LENGTH = 4096
    private const val MAX_JS_STATEMENTS = 10_000L

    private val VALID_VAR_ID_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<Pair<String, String>, (Double) -> Double>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, (Double) -> Double>): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val jsLock = Any()
    private val graalEngine: Engine by lazy {
        Engine.newBuilder("js")
            .option("engine.WarnInterpreterOnly", "false")
            .build()
    }
    private var jsContext: Context? = null
    private var jsContextGeneration: Long = 0L

    private fun getOrCreateContextLocked(): Pair<Context, Long> {
        val existing = jsContext
        if (existing != null) return existing to jsContextGeneration
        val created = Context.newBuilder("js")
            .engine(graalEngine)
            .allowAllAccess(false)
            .allowHostAccess(HostAccess.NONE)
            .allowHostClassLookup { false }
            .allowIO(false)
            .allowNativeAccess(false)
            .allowCreateThread(false)
            .allowCreateProcess(false)
            .allowEnvironmentAccess(EnvironmentAccess.NONE)
            .resourceLimits(ResourceLimits.newBuilder().statementLimit(MAX_JS_STATEMENTS, null).build())
            .build()
        jsContext = created
        jsContextGeneration++
        return created to jsContextGeneration
    }

    private fun resetContextLocked() {
        val old = jsContext
        jsContext = null
        jsContextGeneration++
        if (old != null) {
            runCatching { old.close(true) }
        }
    }

    private fun requireValidVarId(varId: String) {
        require(VALID_VAR_ID_REGEX.matches(varId)) {
            "Invalid equation variable identifier: '$varId'"
        }
    }

    private val JS_CALL_OR_COLLECTION_REGEX = Regex("""[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*\s*\(|\[""")
    private val EUROPEAN_DECIMAL_COMMA_REGEX = Regex("""(?<=\d),(?=\d)""")

    /**
     * Normalises European comma-decimal literals (e.g. `0,75 * X - 48`) to dot-decimals
     * when the expression contains no JavaScript function calls or array literals.
     * Without this, `0,75 * X` falls through to GraalJS where `,` is the JS comma operator
     * and silently evaluates to `75 * X` (100× wrong).
     */
    fun normalizeEquation(equation: String): String {
        val trimmed = equation.trim()
        if (!trimmed.contains(',')) return trimmed
        if (JS_CALL_OR_COLLECTION_REGEX.containsMatchIn(trimmed)) return trimmed
        return EUROPEAN_DECIMAL_COMMA_REGEX.replace(trimmed, ".")
    }

    fun compile(equation: String, varId: String = "X"): (Double) -> Double {
        requireValidVarId(varId)
        require(equation.length <= MAX_EQUATION_LENGTH) {
            "Equation exceeds maximum length ($MAX_EQUATION_LENGTH chars)"
        }
        val normalized = normalizeEquation(equation)
        if (normalized.isBlank() || normalized == varId) return { it }
        val key = varId to normalized
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }
        val compiled = tryCompileArithmetic(normalized, varId) ?: compileWithGraalJs(normalized, varId)
        synchronized(cacheLock) {
            cache[key] = compiled
        }
        return compiled
    }

    fun evaluate(value: Double, equation: String, varId: String = "X"): Double =
        compile(equation, varId)(value)

    fun evaluateArray(rawValues: DoubleArray, equation: String, varId: String = "X"): DoubleArray {
        requireValidVarId(varId)
        require(equation.length <= MAX_EQUATION_LENGTH) {
            "Equation exceeds maximum length ($MAX_EQUATION_LENGTH chars)"
        }
        val normalized = normalizeEquation(equation)
        if (normalized.isBlank() || normalized == varId) return rawValues
        val fn = compile(normalized, varId)
        return DoubleArray(rawValues.size) { i -> fn(rawValues[i]) }
    }

    /**
     * Direct sandboxed GraalJS evaluation exposed to tests so parity with the pure-Kotlin
     * arithmetic evaluator can be verified across the full XDF equation corpus.
     */
    fun compileWithGraalJs(expr: String, varId: String): (Double) -> Double {
        requireValidVarId(varId)
        require(expr.length <= MAX_EQUATION_LENGTH) {
            "Equation exceeds maximum length ($MAX_EQUATION_LENGTH chars)"
        }
        val source = Source.newBuilder("js", "(function($varId) { \"use strict\"; return ($expr); })", "mxt-eq.js")
            .cached(true)
            .buildLiteral()

        var boundGen = -1L
        var boundFn: Value? = null

        fun evalSourceLocked(ctx: Context): Value {
            ctx.resetLimits()
            return try {
                val fn = ctx.eval(source)
                if (!fn.canExecute()) {
                    throw IllegalArgumentException("Equation did not compile to a callable function: $expr")
                }
                fn
            } catch (e: PolyglotException) {
                if (e.isResourceExhausted || e.isCancelled) {
                    resetContextLocked()
                    throw IllegalArgumentException("Equation exceeded execution limit: $expr", e)
                }
                throw IllegalArgumentException("Invalid equation '$expr': ${e.message}", e)
            }
        }

        // Validate compilation eagerly under the sandbox so syntax errors fail at compile time.
        synchronized(jsLock) {
            val (ctx, gen) = getOrCreateContextLocked()
            boundFn = evalSourceLocked(ctx)
            boundGen = gen
        }

        return { value ->
            synchronized(jsLock) {
                val (ctx, gen) = getOrCreateContextLocked()
                val fn = if (boundGen == gen && boundFn != null) {
                    boundFn!!
                } else {
                    evalSourceLocked(ctx).also {
                        boundFn = it
                        boundGen = gen
                    }
                }
                ctx.resetLimits()
                val result = try {
                    fn.execute(value)
                } catch (e: PolyglotException) {
                    if (e.isResourceExhausted || e.isCancelled) {
                        resetContextLocked()
                        boundFn = null
                        boundGen = -1L
                        throw IllegalArgumentException("Equation exceeded execution limit: $expr", e)
                    }
                    throw IllegalArgumentException("Equation evaluation failed for '$expr': ${e.message}", e)
                }
                if (!result.isNumber) {
                    throw IllegalArgumentException("Equation did not return a number: $expr")
                }
                result.asDouble()
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Pure-Kotlin IEEE-754 recursive-descent arithmetic compiler
    // ─────────────────────────────────────────────────────────────────────

    fun tryCompileArithmetic(expr: String, varId: String): ((Double) -> Double)? {
        val parser = ArithmeticParser(expr, varId)
        val node = parser.parseExpression() ?: return null
        if (!parser.isAtEnd()) return null
        return specialize(node)
    }

    private sealed interface Expr {
        fun eval(x: Double): Double
    }

    private class Const(val value: Double) : Expr {
        override fun eval(x: Double): Double = value
    }

    private object Var : Expr {
        override fun eval(x: Double): Double = x
    }

    private class Neg(val operand: Expr) : Expr {
        override fun eval(x: Double): Double = -operand.eval(x)
    }

    private class Add(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) + right.eval(x)
    }

    private class Sub(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) - right.eval(x)
    }

    private class Mul(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) * right.eval(x)
    }

    private class Div(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) / right.eval(x)
    }

    /**
     * Specialize the highest-frequency calibration shapes into flat lambdas while
     * preserving the exact left-to-right IEEE-754 operation order of the AST.
     */
    private fun specialize(node: Expr): (Double) -> Double = when (node) {
        is Const -> {
            val c = node.value
            { c }
        }
        Var -> { x -> x }
        is Mul -> when {
            node.left is Const && node.right === Var -> {
                val a = node.left.value
                { x -> a * x }
            }
            node.left === Var && node.right is Const -> {
                val a = node.right.value
                { x -> x * a }
            }
            else -> { x -> node.eval(x) }
        }
        is Div -> when {
            node.left === Var && node.right is Const -> {
                val a = node.right.value
                { x -> x / a }
            }
            node.left is Sub && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val b = node.left.right.value
                val a = node.right.value
                { x -> (x - b) / a }
            }
            node.left is Add && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val b = node.left.right.value
                val a = node.right.value
                { x -> (x + b) / a }
            }
            else -> { x -> node.eval(x) }
        }
        is Add -> when {
            node.left is Mul && node.left.left is Const && node.left.right === Var && node.right is Const -> {
                val a = node.left.left.value
                val b = node.right.value
                { x -> a * x + b }
            }
            node.left is Mul && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val a = node.left.right.value
                val b = node.right.value
                { x -> x * a + b }
            }
            node.left === Var && node.right is Const -> {
                val b = node.right.value
                { x -> x + b }
            }
            else -> { x -> node.eval(x) }
        }
        is Sub -> when {
            node.left is Mul && node.left.left is Const && node.left.right === Var && node.right is Const -> {
                val a = node.left.left.value
                val b = node.right.value
                { x -> a * x - b }
            }
            node.left is Mul && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val a = node.left.right.value
                val b = node.right.value
                { x -> x * a - b }
            }
            node.left === Var && node.right is Const -> {
                val b = node.right.value
                { x -> x - b }
            }
            else -> { x -> node.eval(x) }
        }
        else -> { x -> node.eval(x) }
    }

    private class ArithmeticParser(private val src: String, private val varId: String) {
        private var pos = 0

        fun isAtEnd(): Boolean {
            skipWhitespace()
            return pos == src.length
        }

        fun parseExpression(): Expr? {
            var left = parseTerm() ?: return null
            while (true) {
                skipWhitespace()
                if (pos >= src.length) break
                val op = src[pos]
                if (op != '+' && op != '-') break
                pos++
                val right = parseTerm() ?: return null
                left = if (op == '+') Add(left, right) else Sub(left, right)
            }
            return left
        }

        private fun parseTerm(): Expr? {
            var left = parseUnary() ?: return null
            while (true) {
                skipWhitespace()
                if (pos >= src.length) break
                val op = src[pos]
                if (op != '*' && op != '/') break
                // "**" is JS exponentiation; defer to GraalJS.
                if (op == '*' && pos + 1 < src.length && src[pos + 1] == '*') return null
                pos++
                val right = parseUnary() ?: return null
                left = if (op == '*') Mul(left, right) else Div(left, right)
            }
            return left
        }

        private fun parseUnary(): Expr? {
            skipWhitespace()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '+' -> {
                    pos++
                    parseUnary()
                }
                '-' -> {
                    pos++
                    val inner = parseUnary() ?: return null
                    if (inner is Const) Const(-inner.value) else Neg(inner)
                }
                else -> parsePrimary()
            }
        }

        private fun parsePrimary(): Expr? {
            skipWhitespace()
            if (pos >= src.length) return null
            val ch = src[pos]
            if (ch == '(') {
                pos++
                val inner = parseExpression() ?: return null
                skipWhitespace()
                if (pos >= src.length || src[pos] != ')') return null
                pos++
                return inner
            }
            if (ch in '0'..'9' || ch == '.') {
                return parseNumber()
            }
            if (isIdentStart(ch)) {
                val start = pos
                pos++
                while (pos < src.length && isIdentPart(src[pos])) pos++
                val ident = src.substring(start, pos)
                // Only accept exact match on varId; function calls, Math.*, etc. fall back to GraalJS.
                return if (ident == varId) Var else null
            }
            return null
        }

        private fun parseNumber(): Expr? {
            val start = pos
            // Reject hex / binary / octal JS literals (0x, 0b, 0o) and let GraalJS handle them.
            if (src[pos] == '0' && pos + 1 < src.length) {
                val next = src[pos + 1]
                if (next == 'x' || next == 'X' || next == 'b' || next == 'B' || next == 'o' || next == 'O') {
                    return null
                }
            }
            var hasDigits = false
            while (pos < src.length && src[pos] in '0'..'9') {
                hasDigits = true
                pos++
            }
            if (pos < src.length && src[pos] == '.') {
                pos++
                while (pos < src.length && src[pos] in '0'..'9') {
                    hasDigits = true
                    pos++
                }
            }
            if (!hasDigits) return null
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                val expStart = pos
                while (pos < src.length && src[pos] in '0'..'9') pos++
                if (pos == expStart) return null
            }
            // Reject trailing identifier characters (e.g. BigInt `10n` or invalid token).
            if (pos < src.length && isIdentStart(src[pos])) return null
            val value = src.substring(start, pos).toDoubleOrNull() ?: return null
            return Const(value)
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun isIdentStart(ch: Char): Boolean =
            ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '$'

        private fun isIdentPart(ch: Char): Boolean =
            isIdentStart(ch) || ch in '0'..'9'
    }
}
