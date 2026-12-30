package cn.duoshelf

import java.io.File

class PrivateApp : DuoShelfApp(), PrivateStorage {
    override var privateVolume: File? = null
    override var television: Boolean = false
}
