package bombaclip.karasu

import android.content.ClipData
import android.content.pm.PackageManager
import android.os.Build
import android.os.Parcel
import android.os.Process
import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

object ShizukuClipboard {
    data class Status(val uid: Int, val granted: Boolean)

    // Call on a worker. Even a live Binder may disappear between any two calls.
    fun status(): Status? = try {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) null
        else Status(Shizuku.getUid(), Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED)
    } catch (_: RuntimeException) {
        null
    }

    // Before Q the normal clipboard listener can operate in the background.
    // IClipboard added setPrimaryClipAsPackage in S and attribution/device in U.
    fun transaction(sdk: Int) = when (sdk) {
        29, 30 -> 3
        in 31..36 -> 4
        else -> null
    }

    fun read(): String? {
        val sdk = Build.VERSION.SDK_INT
        val code = transaction(sdk) ?: return null
        if (status()?.granted != true) return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            val service = SystemServiceHelper.getSystemService("clipboard") ?: return null
            val binder = ShizukuBinderWrapper(service)
            data.writeInterfaceToken("android.content.IClipboard")
            data.writeString("com.android.shell")
            if (sdk >= 34) data.writeString(null)
            data.writeInt(Process.myUid() / 100_000) // Android PER_USER_RANGE
            if (sdk >= 34) data.writeInt(0)
            if (!binder.transact(code, data, reply, 0)) return null
            reply.readException()
            if (reply.readInt() == 0) return null
            val clip = ClipData.CREATOR.createFromParcel(reply)
            if (clip.itemCount == 0) return null
            val item = clip.getItemAt(0)
            if (item.uri != null || item.intent != null) null else item.text?.toString()
        } catch (e: Exception) {
            Log.w("Bombaclip", "Clipboard IPC unavailable (${e.javaClass.simpleName})")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
