package org.kornlinux

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.system.Os
import com.termux.x11.CmdEntryPoint
import java.io.File
import java.io.FileOutputStream

/** Un écran graphique dans son propre processus : le serveur X vit et s'arrête avec lui. */
abstract class DisplayService(private val number: Int) : Service() {
    private lateinit var server: CmdEntryPoint

    override fun onCreate() {
        super.onCreate()
        val linux = Linux(applicationContext)
        val tmp = linux.file("/tmp")
        // Restes d'un arrêt brutal : ils empêcheraient le serveur de démarrer.
        listOf(".X11-unix/X$number", ".X$number-lock").forEach { File(tmp, it).delete() }
        FileOutputStream(linux.log, true).use { Os.dup2(it.fd, 2) }
        Os.setenv("TMPDIR", tmp.path, true)
        Os.setenv("XKB_CONFIG_ROOT", linux.file("/usr/share/X11/xkb").path, true)
        server = try { CmdEntryPoint(":$number", "-noreset", "-nolisten", "tcp") } catch (e: IllegalStateException) {
            linux.log("Écran $number : $e")
            return onDestroy()
        }
    }

    override fun onBind(intent: Intent): IBinder = server
    override fun onDestroy() = Process.killProcess(Process.myPid())

    companion object {
        val all = listOf(DisplayService1::class, DisplayService2::class, DisplayService3::class,
            DisplayService4::class, DisplayService5::class, DisplayService6::class)
    }
}

class DisplayService1 : DisplayService(1)
class DisplayService2 : DisplayService(2)
class DisplayService3 : DisplayService(3)
class DisplayService4 : DisplayService(4)
class DisplayService5 : DisplayService(5)
class DisplayService6 : DisplayService(6)
