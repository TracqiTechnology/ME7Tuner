package data.logs

import data.model.EcuPlatform
import ecu.registry.EcuModules

/** Which kinds of log a car of each ECU family reads, as MxT reads logs today. */
object LogPolicy {
    sealed interface Verdict {
        data object Accepted : Verdict
        /** [text] is what the screen shows: the file, what it is, what this car reads. */
        data class Refused(val text: String) : Verdict
    }

    fun accepted(family: EcuPlatform): List<LogKind> =
        EcuModules.forPlatform(family).logs.acceptedLogKinds

    /** "ME7Logger CSV, MxT Logger CSV, Zeitronix" */
    fun reads(family: EcuPlatform): String = accepted(family).joinToString(", ") { it.label }

    /** What a screen shows for a file that is not a log MxT reads at all. */
    fun unrecognisedText(fileName: String, facts: LogFacts): String =
        "$fileName isn't a log MxT reads (${facts.reason ?: "unrecognised file"}). " +
            "Supported: ME7Logger CSV, Dyno Spectrum DS1, Zeitronix."

    fun judge(fileName: String, facts: LogFacts, family: EcuPlatform): Verdict {
        if (!facts.recognised) return Verdict.Refused(unrecognisedText(fileName, facts))
        if (facts.kind in accepted(family)) return Verdict.Accepted
        val kindText = facts.kind.impliedFamily
            ?.let { "a ${facts.kind.label} log (${it.shortName})" }
            ?: "a ${facts.kind.label} file"
        return Verdict.Refused("Refused $fileName: $kindText. This car is ${family.shortName}; it reads ${reads(family)}.")
    }
}
