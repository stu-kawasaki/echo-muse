package jp.nuits.echomuse.service

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import jp.nuits.echomuse.ui.MainActivity

/** The optional home-app entry. The manifest ships it disabled, so installing the app never changes the home app. */
internal object HomeEntry {
    const val ALIAS = "jp.nuits.echomuse.ui.HomeAlias"
    const val OTHER_LAUNCHER = "bitpit.launcher"

    /** Whether the user has made Echo Muse the home app. */
    fun isHome(context: Context): Boolean = Build.VERSION.SDK_INT >= 29 &&
        context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_HOME) == true

    fun setOffered(context: Context, offered: Boolean) = context.packageManager.setComponentEnabledSetting(
        ComponentName(context, ALIAS),
        if (offered) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        PackageManager.DONT_KILL_APP,
    )

    /**
     * Android keeps home screens apart from other tasks, so an explicit intent would open a second MainActivity.
     * Only an intent without a component reaches the home screen itself.
     */
    fun homeIntent(context: Context): Intent = Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_HOME)
        .setPackage(context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun frontIntent(context: Context): Intent = if (isHome(context)) homeIntent(context) else {
        Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
        )
    }
}
