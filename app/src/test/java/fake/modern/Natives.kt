package fake.modern

object Natives {
    var mockVersion: Int = 32680
    var mockIsManager: Boolean = true
    val grantedMap = linkedMapOf<String, Profile>()

    fun reset(version: Int = 32680, isManager: Boolean = true) {
        mockVersion = version
        mockIsManager = isManager
        grantedMap.clear()
    }

    fun getVersion(): Int = mockVersion

    fun isManager(): Boolean = mockIsManager

    fun getSuperuserCount(): Int = grantedMap.values.count { it.allowSu }

    fun getAppProfile(key: String?, uid: Int): Profile {
        val k = key.orEmpty()
        return grantedMap[k] ?: Profile(
            name = k,
            currentUid = uid,
            allowSu = false,
            context = "u:r:ksu:s0",
            flags = 1L
        )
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
        var context: String = "u:r:ksu:s0",
        var nonRootUseDefault: Boolean = true,
        var umountModules: Boolean = true,
        var flags: Long = 1L
    ) {
        constructor() : this("")
    }
}
