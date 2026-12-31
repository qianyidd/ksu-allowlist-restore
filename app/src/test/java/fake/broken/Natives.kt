package fake.broken

object Natives {
    fun getVersion(): Int = 32680
    fun getAppProfile(key: String?, uid: Int): Profile = Profile(key.orEmpty(), uid, false)
    // Intentionally missing setAppProfile(Profile)

    data class Profile(
        var name: String = "",
        var currentUid: Int = 0,
        var allowSu: Boolean = false
    ) {
        constructor() : this("")
    }
}
