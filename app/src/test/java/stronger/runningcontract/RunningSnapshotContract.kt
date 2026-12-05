package stronger.runningcontract

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** Which snapshot a payload must be. */
enum class Variant {
    /** What the Gym app reads: exactly 180 daily Fatigue entries. */
    Window180,

    /** The one-off export for the laptop backtest: every day, at least one. */
    FullHistory,
}

/** The answer of [RunningSnapshotContract.check]. */
sealed interface SnapshotCheck {
    /** The payload matches the contract at [formatVersion]. */
    data class Valid(val formatVersion: Int) : SnapshotCheck

    /** The payload is from a newer contract than this reader knows. Treat the read as failed, not as corrupt. */
    data class Newer(val formatVersion: Int) : SnapshotCheck

    /** The payload breaks the contract. */
    data class Invalid(val errors: List<String>) : SnapshotCheck
}

/** Checks Running snapshot payloads against the master schema in this module's resources. */
object RunningSnapshotContract {
    /** The newest format version this schema describes. */
    const val FORMAT_VERSION = 1

    private const val DIR = "/stronger/runningcontract/"
    const val SCHEMA_FILE = "running-snapshot.schema.json"
    const val CHECKSUM_FILE = "SHA256SUMS"
    val EXAMPLE_NAMES = listOf("normal", "empty-history", "run-without-effort-score", "newer-version")

    private val mapper = ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val schemaNode: JsonNode by lazy { mapper.readTree(resource(SCHEMA_FILE)) }
    private val fullHistorySchema: JsonSchema by lazy { compile(schemaNode) }
    private val window180Schema: JsonSchema by lazy {
        compile((schemaNode.deepCopy<ObjectNode>()).put("\$ref", "#/\$defs/Snapshot180Days"))
    }

    /** Checks [json] (text of a snapshot) against [variant]. Never throws on bad input. */
    fun check(json: String, variant: Variant = Variant.Window180): SnapshotCheck {
        val root = try {
            mapper.readTree(json)
        } catch (e: Exception) {
            return SnapshotCheck.Invalid(listOf("not JSON: ${e.message?.lineSequence()?.first()}"))
        }
        if (root == null || !root.isObject) return SnapshotCheck.Invalid(listOf("the payload is not a JSON object"))

        val version = root.get("formatVersion")
        if (version != null && version.isIntegralNumber && version.canConvertToInt() && version.asInt() > FORMAT_VERSION) {
            return SnapshotCheck.Newer(version.asInt())
        }

        val schema = if (variant == Variant.Window180) window180Schema else fullHistorySchema
        val errors = schema.validate(root).map { it.message }.toMutableList()
        if (errors.isEmpty()) {
            errors += instantErrors(root)
            errors += fatigueDayErrors(root.get("fatigue"))
        }
        return if (errors.isEmpty()) SnapshotCheck.Valid(FORMAT_VERSION) else SnapshotCheck.Invalid(errors)
    }

    /** The text of the example payload [name] (one of [EXAMPLE_NAMES]). */
    fun example(name: String): String = resource("examples/$name.json")

    /** The `SHA256SUMS` file as stored: file path to hex digest. Paths are relative to the contract folder. */
    fun readChecksums(): Map<String, String> =
        resource(CHECKSUM_FILE).lineSequence().filter { it.isNotBlank() }.associate {
            val (digest, path) = it.split("  ", limit = 2)
            path to digest
        }

    /** The digests the stored files really have. A drift test compares this to [readChecksums]. */
    fun computeChecksums(): Map<String, String> =
        (listOf(SCHEMA_FILE) + EXAMPLE_NAMES.map { "examples/$it.json" }).associateWith { sha256(bytes(it)) }

    /** The schema's pattern checks the shape of an instant; this checks that it exists (not 2025-02-30T25:61:61Z). */
    private fun instantErrors(root: JsonNode): List<String> {
        val texts = listOf("generatedAt" to root.get("generatedAt")) +
            root.get("runs").map { "run endTime" to it.get("endTime") }
        return texts.mapNotNull { (name, node) ->
            try { Instant.parse(node.asText()); null } catch (e: DateTimeParseException) { "$name ${node.asText()} is not a real instant" }
        }
    }

    /** Dates must run oldest first with no gap; a schema cannot say that. */
    private fun fatigueDayErrors(fatigue: JsonNode): List<String> {
        val days = fatigue.map { it.get("date").asText() }.map {
            try { LocalDate.parse(it) } catch (e: Exception) { return listOf("fatigue date $it is not a calendar day") }
        }
        for (i in 1 until days.size) {
            if (days[i] != days[i - 1].plusDays(1)) {
                return listOf("fatigue day ${days[i]} does not follow ${days[i - 1]}: days must be consecutive, oldest first")
            }
        }
        return emptyList()
    }

    private fun compile(node: JsonNode): JsonSchema =
        JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(node)

    private fun bytes(name: String): ByteArray =
        (RunningSnapshotContract::class.java.getResourceAsStream(DIR + name) ?: error("missing resource $name")).use { it.readBytes() }

    private fun resource(name: String): String = bytes(name).toString(Charsets.UTF_8)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
