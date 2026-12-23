package org.evensteven.phone.data

import org.evensteven.phone.model.PathProfile
import org.evensteven.phone.model.PathProfiles
import org.evensteven.phone.model.TurnRelayTransport
import org.json.JSONArray
import org.json.JSONObject

/** [PathProfiles] as text for the encrypted line store and the settings backup. */
object PathProfileRecords {

    /** Without [secrets] both passwords are left empty. */
    fun encodeProfiles(profiles: List<PathProfile>, secrets: Boolean = true): JSONArray = JSONArray().apply {
        profiles.forEach { p ->
            put(
                JSONObject()
                    .put("id", p.id).put("name", p.name)
                    .put("proxyHost", p.proxyHost).put("proxyPort", p.proxyPort ?: JSONObject.NULL)
                    .put("proxyUsername", p.proxyUsername)
                    .put("proxyPassword", if (secrets) p.proxyPassword else "")
                    .put("proxyAuthRequired", p.proxyAuthRequired).put("proxyTls", p.proxyTls)
                    .put("turnHost", p.turnHost).put("turnPort", p.turnPort ?: JSONObject.NULL)
                    .put("turnUsername", p.turnUsername)
                    .put("turnPassword", if (secrets) p.turnPassword else "")
                    .put("turnRealm", p.turnRealm).put("turnTransport", p.turnTransport.name)
                    .put("directAudio", p.directAudio)
            )
        }
    }

    /** Throws on anything unreadable: a guessed profile could send a line the wrong way. */
    fun decodeProfiles(rows: JSONArray): List<PathProfile> = (0 until rows.length()).map { i ->
        val o = rows.getJSONObject(i)
        PathProfile(
            id = o.getString("id"),
            name = o.getString("name"),
            proxyHost = o.getString("proxyHost"),
            proxyPort = if (o.isNull("proxyPort")) null else o.getInt("proxyPort"),
            proxyUsername = o.getString("proxyUsername"),
            proxyPassword = o.getString("proxyPassword"),
            proxyAuthRequired = o.getBoolean("proxyAuthRequired"),
            proxyTls = o.getBoolean("proxyTls"),
            turnHost = o.getString("turnHost"),
            turnPort = if (o.isNull("turnPort")) null else o.getInt("turnPort"),
            turnUsername = o.getString("turnUsername"),
            turnPassword = o.getString("turnPassword"),
            turnRealm = o.getString("turnRealm"),
            turnTransport = TurnRelayTransport.valueOf(o.getString("turnTransport")),
            directAudio = o.getBoolean("directAudio"),
        )
    }.also { all ->
        require(all.none { it.id.isBlank() || it.isBuiltIn } && all.distinctBy { it.id }.size == all.size)
    }

    fun encode(paths: PathProfiles): String = JSONObject()
        .put("profiles", encodeProfiles(paths.saved))
        .put("bindings", JSONObject(paths.bindings))
        .toString()

    fun decode(text: String): PathProfiles {
        val o = JSONObject(text)
        val bindings = o.getJSONObject("bindings")
        return PathProfiles(
            decodeProfiles(o.getJSONArray("profiles")),
            bindings.keys().asSequence().associateWith { bindings.getString(it) },
        )
    }

    /**
     * A backup without credentials has empty passwords. The phone's own are kept only for the same
     * profile with the same server and user, so an edited file cannot send them somewhere else.
     */
    fun keepSecrets(restored: List<PathProfile>, current: List<PathProfile>): List<PathProfile> = restored.map { r ->
        val c = current.firstOrNull { it.id == r.id } ?: return@map r
        val sameProxy = r.proxyHost == c.proxyHost && r.proxyPort == c.proxyPort &&
            r.proxyUsername == c.proxyUsername && r.proxyTls == c.proxyTls
        val sameTurn = r.turnHost == c.turnHost && r.turnPort == c.turnPort &&
            r.turnUsername == c.turnUsername && r.turnTransport == c.turnTransport
        r.copy(
            proxyPassword = if (r.proxyPassword.isEmpty() && sameProxy) c.proxyPassword else r.proxyPassword,
            turnPassword = if (r.turnPassword.isEmpty() && sameTurn) c.turnPassword else r.turnPassword,
        )
    }
}
