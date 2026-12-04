package org.metalmind.wireplug.data

/** Where a container's port is reachable from the phone. */
data class ContainerTarget(val ip: String, val port: Int, val how: String)

/** A target, or the reason this port cannot be forwarded (shown in the picker). */
class TargetResult(val target: ContainerTarget?, val reason: String) {
    val ok: Boolean get() = target != null
}

/** What a re-sync produced. */
data class SyncResult(val forwards: List<Forward>, val notes: List<String>)

/**
 * Turns the server's container list and the user's selections into forwards.
 *
 * A forward needs an address the phone can reach in both Home and Away mode
 * (F9), and a container's own address is only usable when it is inside the
 * tunnel's allowed IPs. Bridge containers sit on the Docker bridge, which is
 * not, so they are reached through the port the host published instead.
 *
 * Pure: no network, no storage, so all of it is unit-testable.
 */
object UnraidPlan {

    fun targetFor(
        c: UnraidContainer,
        containerPort: Int,
        serverIp: String,
    ): TargetResult {
        val entry = c.ports.firstOrNull { it.privatePort == containerPort && it.tcp }
            ?: return TargetResult(null, "port $containerPort is not published as TCP")
        if (!c.running) return TargetResult(null, "container is ${c.state.lowercase()}")

        // host (and container:<id>) mode: the port is bound on the server itself.
        if (c.networkMode == "host" || c.networkMode.startsWith("container:")) {
            return TargetResult(ContainerTarget(serverIp, containerPort, "host network"), "ok")
        }
        // A port the host published is reachable on the server address from
        // anywhere the server is, so it always wins. This is the usual Unraid
        // case and covers every bridge container.
        entry.publicPort?.let { pub ->
            return TargetResult(ContainerTarget(serverIp, pub, "published port"), "ok")
        }
        // With no published port the container needs its own LAN address, which
        // macvlan and br0 give it. The Docker bridge address is not routed past
        // the server, so an address only counts when it sits on the server's own
        // subnet — the tunnel's allowed IPs are no test, since they are often
        // 0.0.0.0/0 and would claim the bridge is reachable when it is not.
        val lanIp = c.containerIps.firstOrNull { sameSubnet(it, serverIp) }
        if (lanIp != null) return TargetResult(ContainerTarget(lanIp, containerPort, "container address"), "ok")

        val own = c.containerIps.firstOrNull()
        return TargetResult(
            null,
            if (own != null) "no published port, and $own is only reachable on the server itself"
            else "no published port to forward",
        )
    }

    /** The TCP ports worth offering for a container in the picker. */
    fun optionsFor(c: UnraidContainer, serverIp: String): List<Pair<Int, TargetResult>> {
        val seen = linkedSetOf<Int>()
        c.ports.filter { it.tcp }.forEach { seen.add(it.privatePort) }
        return seen.sorted().map { it to targetFor(c, it, serverIp) }
    }

    /** The first free local port at or above 1024, preferring [preferred]. */
    fun allocateLocalPort(preferred: Int, taken: Set<Int>): Int {
        if (preferred in 1024..65535 && preferred !in taken) return preferred
        var p = 1024
        while (p <= 65535) {
            if (p !in taken) return p
            p++
        }
        return 0
    }

    fun planForwards(
        containers: List<UnraidContainer>,
        selections: List<ContainerSelection>,
        existing: List<Forward>,
        serverIp: String,
        proxyPort: Int,
        proxyEnabled: Boolean,
    ): SyncResult {
        val byName = containers.associateBy { it.name }
        val notes = mutableListOf<String>()
        val wanted = selections.associateBy { it.key }
        val counts = selections.groupingBy { it.container }.eachCount()

        // Every existing row keeps its place in the output, so every local port
        // is spoken for; only new rows need a fresh one. The proxy counts too.
        val taken = mutableSetOf<Int>()
        existing.forEach { taken.add(it.localPort) }
        if (proxyEnabled) taken.add(proxyPort)

        val byKey = existing.mapNotNull { f -> f.source?.let { it.key to f } }.toMap()

        fun nameFor(sel: ContainerSelection) =
            if ((counts[sel.container] ?: 0) > 1) "${sel.container} ${sel.port}" else sel.container

        fun build(sel: ContainerSelection, keep: Forward?): Forward? {
            val c = byName[sel.container]
            if (c == null) {
                notes.add("${sel.container}: no longer on the server")
                return keep?.copy(enabled = false, note = "no longer on the server")
            }
            val t = targetFor(c, sel.port, serverIp)
            if (!t.ok) {
                notes.add("${sel.container}:${sel.port}: ${t.reason}")
                return keep?.copy(enabled = false, note = t.reason)
            }
            val target = t.target!!
            // An existing row keeps its own local port, so a re-sync does not
            // bounce a listener that is already serving (F12).
            val local = keep?.localPort ?: allocateLocalPort(sel.port, taken)
            if (local == 0) {
                notes.add("${sel.container}: no free local port")
                return keep?.copy(enabled = false, note = "no free local port")
            }
            taken.add(local)
            return Forward(
                id = keep?.id ?: java.util.UUID.randomUUID().toString(),
                name = nameFor(sel),
                localPort = local,
                remoteIp = target.ip,
                remotePort = target.port,
                enabled = keep?.enabled ?: true,
                source = ForwardSource(sel.container, sel.port),
                note = "",
            )
        }

        val matched = mutableSetOf<String>()
        val out = existing.map { f ->
            val key = f.source?.key
            if (key == null || key !in wanted) f else {
                wanted[key]?.let { sel -> build(sel, f) }?.also { matched.add(key) } ?: f
            }
        }.toMutableList()

        for (sel in selections) {
            if (sel.key in matched || byKey.containsKey(sel.key)) continue
            build(sel, null)?.let { out.add(it); matched.add(sel.key) }
        }

        // Tagged rows the server no longer supports: switched off, never deleted.
        val finalList = out.map { f ->
            val key = f.source?.key ?: return@map f
            if (key in matched) f
            else f.copy(enabled = false, note = f.note.ifBlank { "no longer selected on the server" })
        }
        return SyncResult(finalList, notes)
    }
}
