package sh.hnet.secondos.protocol.wire

/** The outcome of both [Hello]s (LOGIKA-2 §5). */
sealed interface Agreement {
    /** The protocol version in use and the services both sides speak, with the lower of their versions. */
    data class Agreed(val version: Int, val services: Map<Int, Int>) : Agreement {
        fun has(service: Service): Boolean = service.id in services
    }

    /** No common version: the peer is newer than this build (update this app) or older (update the peer). */
    data class Mismatch(val peerIsNewer: Boolean) : Agreement
}

object Negotiation {
    fun localHello(device: DeviceInfo, services: List<Service>, systemMin: String? = null, systemMax: String? = null) = Hello(
        coreVersion = Versions.CORE,
        protocolMin = Versions.PROTOCOL_MIN,
        protocolMax = Versions.PROTOCOL_MAX,
        services = services.map { ServiceVersion(it.id, it.version) },
        device = device,
        systemMin = systemMin,
        systemMax = systemMax,
    )

    fun agree(local: Hello, remote: Hello): Agreement {
        val version = minOf(local.protocolMax, remote.protocolMax)
        if (version < maxOf(local.protocolMin, remote.protocolMin)) return Agreement.Mismatch(peerIsNewer = remote.protocolMin > local.protocolMax)
        val remoteServices = remote.services.associate { it.id to it.version }
        val common = local.services.mapNotNull { s -> remoteServices[s.id]?.let { s.id to minOf(it, s.version) } }.toMap()
        return Agreement.Agreed(version, common)
    }
}
