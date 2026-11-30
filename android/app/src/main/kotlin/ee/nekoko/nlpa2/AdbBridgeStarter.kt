package ee.nekoko.nlpa2

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import kotlin.system.exitProcess

/**
 * The entry point a person runs over ADB.
 *
 * `adb shell` can start a process as the `shell` user, which the platform
 * trusts with the card operations the app is not allowed to do. The app shows a
 * command that loads its own code and runs this `main` in such a process:
 *
 *     CLASSPATH=$(pm path <pkg> | sed -n 's/^package://p' | head -n1) \
 *         app_process / ee.nekoko.nlpa2.AdbBridgeStarter <pkg>
 *
 * The command carries no secret and downloads nothing; it resolves the
 * installed APK by package each time. The one argument is the running package,
 * which names the app's provider ([AdbBridgeProvider]).
 *
 * This process builds a system context, asks the provider for the nonce of the
 * connection window the app has open, and hands over an [AdbBridgeServer] with
 * that nonce. The app checks that the caller really is `shell` before it takes
 * the binder. Then the process stays, serving the app's calls, until the app
 * stops it or the window is closed.
 */
class AdbBridgeStarter {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val packageName = args.firstOrNull()
            if (packageName.isNullOrBlank()) {
                fail("Run the command the app shows; it names the package to connect to.", 1)
            }

            val context = systemContext()
            actAsShellPackage(context)
            val authority = packageName + AdbBridgeProvider.AUTHORITY_SUFFIX
            val uri = Uri.parse("content://$authority")

            val acquired = try {
                callProvider(authority, AdbBridgeProvider.METHOD_ACQUIRE, null)
            } catch (e: Throwable) {
                fail("Could not reach the app. Is it installed and open? (${e.message})", 2)
            }

            val protocol = acquired?.getInt(AdbBridgeProvider.KEY_PROTOCOL, -1) ?: -1
            if (protocol != AdbBridgeHub.PROTOCOL_VERSION) {
                fail(
                    "This command and the installed app disagree on version " +
                        "($protocol vs ${AdbBridgeHub.PROTOCOL_VERSION}). Update both.",
                    3,
                )
            }

            val nonce = acquired?.getString(AdbBridgeProvider.KEY_NONCE)
            if (nonce.isNullOrBlank()) {
                fail(
                    "No connection is waiting. Open \"Connect using computer\" in the app, " +
                        "then run this within the time it shows.",
                    4,
                )
            }

            val server = AdbBridgeServer(context)
            val registration = Bundle().apply {
                putString(AdbBridgeProvider.KEY_NONCE, nonce)
                putBinder(AdbBridgeProvider.KEY_BINDER, server.asBinder())
            }

            val answer = try {
                callProvider(authority, AdbBridgeProvider.METHOD_REGISTER, registration)
            } catch (e: Throwable) {
                fail("Handing the connection over failed (${e.message}).", 5)
            }

            if (answer?.getBoolean(AdbBridgeProvider.KEY_OK, false) != true) {
                fail(
                    "The app did not accept this connection. It may have timed out; " +
                        "start the connection again from the app.",
                    6,
                )
            }

            println(
                "Connected to the app as shell (uid ${Process.myUid()}). " +
                    "Keep this window open — closing it disconnects.",
            )
            Looper.loop()
        }

        /** Called by the server when the app asks the helper to stop. */
        fun stop() {
            exitProcess(0)
        }

        /**
         * Build a context for a process that the app framework did not start.
         *
         * `ActivityThread.systemMain()` attaches this thread the way a system
         * process is attached and prepares its main looper, which [main] then
         * runs so the handed-over binder is served.
         */
        private fun systemContext(): Context {
            // Newer Android releases (seen on Android 17) no longer prepare the
            // calling thread's looper inside systemMain(), which then fails with
            // "Can't create handler inside thread ... that has not called
            // Looper.prepare()". Prepare it first; prepareMainLooper() throws
            // if one is already set, which is fine.
            if (Looper.myLooper() == null) {
                try {
                    Looper.prepareMainLooper()
                } catch (ignored: Throwable) {
                    if (Looper.myLooper() == null) Looper.prepare()
                }
            }
            val activityThread = Class.forName("android.app.ActivityThread")
            val thread = activityThread.getMethod("systemMain").invoke(null)
            return activityThread.getMethod("getSystemContext").invoke(thread) as Context
        }

        /**
         * The system context reports the package "android" as the caller. Newer
         * Android releases (seen on Android 17) reject that for a shell uid with
         * "Given calling package android does not match caller's uid 2000", so
         * present the shell package instead, the way an adb shell caller is
         * expected to.
         */
        private fun actAsShellPackage(context: Context) {
            val pkg = "com.android.shell"
            setField(context, "mOpPackageName", pkg)
            try {
                val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                val builder = builderClass.getConstructor(Int::class.javaPrimitiveType)
                    .newInstance(Process.myUid())
                builderClass.getMethod("setPackageName", String::class.java).invoke(builder, pkg)
                setField(context, "mAttributionSource", builderClass.getMethod("build").invoke(builder))
            } catch (ignored: Throwable) {
                // Releases without AttributionSource only need the package name.
            }
            setField(context.contentResolver, "mPackageName", pkg)
        }

        private fun setField(target: Any, name: String, value: Any?) {
            var type: Class<*>? = target.javaClass
            while (type != null) {
                try {
                    val field = type.getDeclaredField(name)
                    field.isAccessible = true
                    field.set(target, value)
                    return
                } catch (ignored: NoSuchFieldException) {
                    type = type.superclass
                }
            }
        }

        /**
         * Call the app's provider the way shell tools do. This process is not an
         * app, so the context's content resolver has no application thread and
         * the lookup fails ("Unable to find app for caller"). Ask the activity
         * manager for the provider directly and call it as the shell package.
         */
        private fun callProvider(authority: String, method: String, extras: Bundle?): Bundle? {
            val pkg = "com.android.shell"
            try {
                val binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String::class.java)
                    .invoke(null, "activity") as android.os.IBinder
                val am = Class.forName("android.app.IActivityManager\$Stub")
                    .getMethod("asInterface", android.os.IBinder::class.java)
                    .invoke(null, binder)!!
                val getProvider = am.javaClass.methods.first { it.name == "getContentProviderExternal" }
                val token = android.os.Binder()
                val holder = (if (getProvider.parameterTypes.size >= 4) {
                    getProvider.invoke(am, authority, 0, token, "adb-bridge")
                } else {
                    getProvider.invoke(am, authority, 0, token)
                }) ?: throw IllegalStateException("No provider " + authority)
                val provider = holder.javaClass.getField("provider").get(holder)
                    ?: throw IllegalStateException("No provider " + authority)
                val attribution = try {
                    val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                    val builder = builderClass.getConstructor(Int::class.javaPrimitiveType)
                        .newInstance(Process.myUid())
                    builderClass.getMethod("setPackageName", String::class.java).invoke(builder, pkg)
                    builderClass.getMethod("build").invoke(builder)
                } catch (ignored: Throwable) {
                    null
                }
                val calls = provider.javaClass.methods.filter { it.name == "call" }
                val call = calls.firstOrNull { m ->
                    m.parameterTypes.any { it.name == "android.content.AttributionSource" }
                } ?: calls.first()
                val stringCount = call.parameterTypes.count { it == String::class.java }
                val strings: List<String?> = when (stringCount) {
                    3 -> listOf(authority, method, null)
                    4 -> listOf(pkg, authority, method, null)
                    else -> listOf(pkg, null, authority, method, null)
                }
                var next = 0
                val args = call.parameterTypes.map { type ->
                    when {
                        type == String::class.java -> strings[next++]
                        type == Bundle::class.java -> extras
                        type.name == "android.content.AttributionSource" -> attribution
                        else -> null
                    }
                }.toTypedArray()
                return call.invoke(provider, *args) as Bundle?
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException ?: e
            }
        }

        private fun fail(message: String, code: Int): Nothing {
            System.err.println(message)
            exitProcess(code)
        }
    }
}
