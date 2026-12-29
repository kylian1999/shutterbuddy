package io.github.kylian1999.shutterbridge.camera

/** What a camera's name tells about it. */
object SonyModels {
    private val PREFIXES = listOf("ZV", "ILCE", "ILME", "ILCA", "ILX", "DSC", "NEX", "SLT", "HDR", "FDR")

    /** Sony headphones and speakers say hello over Bluetooth too; this tells the cameras apart. */
    fun looksLikeCamera(name: String): Boolean = name.trim().uppercase().let { n ->
        PREFIXES.any { n == it || n.startsWith("$it-") || (it == "ZV" && n.startsWith("ZV")) }
    }

    private val MODEL = Regex("(${PREFIXES.joinToString("|")})-[A-Z0-9]+")

    /** [name] when it is a model name; people can also give their camera a name of their own. */
    fun modelIn(name: String): String? = name.trim().uppercase().takeIf { MODEL.matches(it) }

    /** The model in a camera's network name: "DIRECT-xxxx:ZV-E10" is a ZV-E10. */
    fun fromSsid(ssid: String): String? = if (ssid.startsWith("DIRECT-")) modelIn(ssid.substringAfter(':', "")) else null
}
