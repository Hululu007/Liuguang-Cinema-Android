package cn.liuguang.cinema

/** Narrow test-only package allowlist. The directory runner additionally
 * requires an empty account store, no Bili session, repositories or pairing. */
internal fun inventoryGuest(name: String) = BuildConfig.DEBUG && name == BuildConfig.APPLICATION_ID &&
    (name == "cn.liuguang.cinema.qa.debug" || name == "cn.liuguang.cinema.inventoryqa.debug" ||
        name == "cn.liuguang.cinema.sitelinkqa.debug")
