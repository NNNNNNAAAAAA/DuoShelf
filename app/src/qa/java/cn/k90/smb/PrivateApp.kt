package cn.k90.smb

import android.app.Application
import java.io.File

class PrivateApp : Application(), PrivateStorage {
    override var privateVolume: File? = null
    override var television: Boolean = false
}
