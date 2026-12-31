package io.github.qianyidd.ksurestore.common

object Constants {
    const val TAG = "KsuRestore"

    const val MODULE_PACKAGE = "io.github.qianyidd.ksurestore"
    const val DEFAULT_MANAGER_PACKAGE = "me.weishu.kernelsu"

    val KNOWN_MANAGER_PACKAGES: Set<String> = linkedSetOf(
        "me.weishu.kernelsu",
        "me.weishu.kernelsu.pr",
        "com.rifsxd.ksunext",
        "com.sukisu.ultra",
        "com.resukisu.resukisu"
    )

    val CANDIDATE_NATIVES_CLASSES: List<String> = listOf(
        "me.weishu.kernelsu.Natives",
        "com.rifsxd.ksunext.Natives",
        "com.sukisu.ultra.Natives",
        "org.bakasu.bakasu.Natives"
    )

    const val BACKUP_DIR_NAME = "ksu-allowlist-backup"
    const val BACKUP_FILE_NAME = "allowlist.json"
    const val RESTORE_LOG_FILE_NAME = "last_restore_log.json"
    const val CONFIG_FILE_NAME = "config.json"

    const val EXTERNAL_BACKUP_PATH = "/storage/emulated/0/$BACKUP_DIR_NAME"
    const val DATA_MEDIA_BACKUP_PATH = "/data/media/0/$BACKUP_DIR_NAME"

    const val HOST_PRIVATE_PREFS_NAME = "ksu_allowlist_restore_host"

    const val KEY_AUTO_RESTORE_ENABLED = "auto_restore_enabled"
    const val KEY_BACKUP_JSON = "backup_json"
    const val KEY_BACKUP_UPDATED_AT = "backup_updated_at"
    const val KEY_LAST_LOG_JSON = "last_log_json"
    const val KEY_FAB_Y_FRACTION = "fab_y_fraction"
    const val KEY_FAB_ON_RIGHT = "fab_on_right"

    const val TRIGGER_AUTO = "AUTO"
    const val TRIGGER_MANUAL = "MANUAL"

    const val SHELL_UID = 2000
    const val SYSTEM_UID = 1000
    const val SHELL_PACKAGE_NAME = "com.android.shell"
}
