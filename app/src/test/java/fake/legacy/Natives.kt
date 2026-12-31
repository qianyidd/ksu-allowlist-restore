package fake.legacy

object Natives {
    var mockVersion: Int = 11900
    var mockBecomeResult: Boolean = true
    val grantedMap = linkedMapOf<String, Profile>()

    fun reset(version: Int = 11900, becomeResult: Boolean = true) {
        mockVersion = version
        mockBecomeResult = becomeResult
        grantedMap.clear()
    }

    fun getVersion(): Int = mockVersion

    fun becomeManager(pkg: String?): Boolean = mockBecomeResult

    fun getAllowList(): IntArray = grantedMap.values.filter { it.allowSu }.map { it.currentUid }.toIntArray()

    fun getAppProfile(key: String?, uid: Int): Profile {
        val k = key.orEmpty()
        return grantedMap[k] ?: Profile(name = k, currentUid = uid, allowSu = false, context = "u:r:su:s0")
    }

    fun setAppProfile(profile: Profile?): Boolean {
        if (profile == null) return false
        grantedMap[profile.name] = profile.copy()
        return true
    }

    data class Profile(
        var name: String = "",
        var currentUid: Int = 0,
        var allowSu: Boolean = false,
        var rootUseDefault: Boolean = true,
        var context: String = "u:r:su:s0",
        var nonRootUseDefault: Boolean = true,
        var umountModules: Boolean = true
    ) {
        constructor() : this("")
    }
}
