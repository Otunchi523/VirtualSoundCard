package com.vsoundcard.app.audio

import android.util.Log
import java.lang.reflect.Method

/**
 * 让本进程可以调用 `android.media.audiopolicy.*` 这类隐藏 API。
 *
 * ## 为什么必须做这件事
 *
 * ART 对非 SDK 接口有运行时限制。targetSdk ≥ 28 的应用去调用被列入
 * blocklist 的隐藏方法时，运行时的表现非常坑：
 *
 * ```
 * java.lang.NoSuchMethodError: android.media.audiopolicy.AudioMixingRule.build []
 * ```
 *
 * 也就是「`getDeclaredMethod` 明明拿得到，一调用就报方法不存在」。
 * 我们上一版卡死在这里：`造混音规则异常: ...AudioMixingRule.build []`。
 *
 * 解法是 `dalvik.system.VMRuntime.setHiddenApiExemptions(...)`：让 ART 把一批类
 * （或方法签名前缀）从隐藏 API 检查里豁免掉。
 *
 * ## 难点：怎么找到这个方法
 *
 * 不同 ROM 上 `VMRuntime` 的形状不一样：
 *
 * - 公开重载可能只有 `Class...` 或只有 `String...`；
 * - 有的 ROM 还留着内部用的 `setHiddenApiExemptions(ArrayList)`；
 * - 反射查找本身也可能被拦（`getDeclaredMethod` 抛 NoSuchMethodException）。
 *
 * 所以这里不猜签名，而是**按名字把所有重载都扫出来**，再按参数类型分别适配：
 * `Class[]` / `String[]` / `Object[]` / `List`。
 *
 * `String...` 那个重载收的是「方法签名前缀」，前缀 `L` 是所有类描述符
 * （`Landroid/media/AudioManager;`）的共同开头，所以传 `L` 等于「全部豁免」——
 * 这是参考实现用的办法，这里作为兜底一起试。
 */
object HiddenApiExemption {

    private const val TAG = "VirtualSoundCard"
    private const val VM_RUNTIME = "dalvik.system.VMRuntime"
    private const val METHOD_NAME = "setHiddenApiExemptions"

    /** 需要豁免的类：混音规则、混音、策略、投影令牌、服务端接口全都要用。 */
    val TARGET_CLASSES: List<String> = listOf(
        "android.media.audiopolicy.AudioMix",
        "android.media.audiopolicy.AudioMix\$Builder",
        "android.media.audiopolicy.AudioMixingRule",
        "android.media.audiopolicy.AudioMixingRule\$Builder",
        "android.media.audiopolicy.AudioPolicy",
        "android.media.audiopolicy.AudioPolicy\$Builder",
        "android.media.audiopolicy.AudioPolicyConfig",
        "android.media.AudioAttributes",
        "android.media.AudioAttributes\$Builder",
        "android.media.AudioManager",
        "android.media.projection.MediaProjection",
        "android.media.projection.IMediaProjection",
        "android.media.projection.IMediaProjection\$Stub",
        "android.media.IAudioService",
        "android.media.IAudioService\$Stub",
        "android.media.IAudioPolicyCallback",
        "android.os.ServiceManager",
        "dalvik.system.VMRuntime"
    )

    data class Result(
        /** 至少有一个重载调用成功。 */
        val ok: Boolean,
        /** 人话版说明，直接进日志。 */
        val detail: String
    )

    @Volatile
    private var cached: Result? = null

    /** 幂等：只需要成功豁免一次。 */
    fun ensure(log: (String) -> Unit): Result {
        cached?.let { return it }
        val result = doExempt(log)
        cached = result
        return result
    }

    /** 忘记上次的结果（下次再试一遍）。 */
    fun invalidate() {
        cached = null
    }

    private fun doExempt(log: (String) -> Unit): Result {
        val vmClass = try {
            Class.forName(VM_RUNTIME)
        } catch (e: Throwable) {
            log("隐藏 API 豁免失败：找不到 $VM_RUNTIME（${rootMessage(e)}）")
            return Result(false, "找不到 VMRuntime")
        }

        val runtime = runtimeInstance(vmClass, log) ?: run {
            log("隐藏 API 豁免失败：取不到 VMRuntime 实例")
            return Result(false, "取不到 VMRuntime 实例")
        }

        val overloads = overloads(vmClass)
        if (overloads.isEmpty()) {
            // Android 12 之后 VMRuntime 上不再保证有这个方法（有些 ROM 直接去掉了）。
            // 没有它也不一定是死路：android.media.audiopolicy.* 属于「unsupported」灰名单，
            // 正常 targetSdk 下反射调用只会打一条警告，不会被拦。
            log("$VM_RUNTIME 上没有 $METHOD_NAME（本 ROM 去掉了这个方法，跳过豁免）")
            log("不用担心：audiopolicy 这些接口本来就在灰名单里，能直接反射调用；下面哪一步真被拦，日志会写清楚")
            return Result(false, "没有 $METHOD_NAME")
        }

        val notes = mutableListOf<String>()
        var succeeded = false
        for (method in overloads) {
            val param = method.parameterTypes.firstOrNull() ?: continue
            val label = label(param)
            runCatching { invoke(method, runtime, param) }
                .onSuccess {
                    succeeded = true
                    notes += "$label 成功（$it）"
                }
                .onFailure { notes += "$label 失败：${rootMessage(it)}" }
        }

        val detail = if (succeeded) {
            notes.joinToString("；")
        } else {
            "全部重载都失败：${notes.joinToString("；")}"
        }
        log(if (succeeded) "隐藏 API 豁免已设置：$detail" else "隐藏 API 豁免失败：$detail")
        return Result(succeeded, detail)
    }

    /** `getRuntime()` 是 AOSP 的写法，有的 ROM 改成了 `getInstance()`，两条都试。 */
    private fun runtimeInstance(vmClass: Class<*>, log: (String) -> Unit): Any? {
        for (name in arrayOf("getRuntime", "getInstance")) {
            val method = runCatching { vmClass.getDeclaredMethod(name) }.getOrNull() ?: continue
            val value = runCatching {
                method.isAccessible = true
                method.invoke(null)
            }.getOrNull()
            if (value != null) {
                log("VMRuntime 实例获取方式：$name")
                return value
            }
        }
        return null
    }

    /**
     * 按名字把所有 `setHiddenApiExemptions` 重载找出来。
     *
     * `getDeclaredMethods()` 在不同 ROM 上表现不一样：有的会过滤掉隐藏方法，
     * 有的不会。这里逐个尝试 `getDeclaredMethods()` / `getMethods()`，
     * 再退回按签名精确查找。
     */
    private fun overloads(vmClass: Class<*>): List<Method> {
        val found = LinkedHashMap<String, Method>()

        runCatching { vmClass.declaredMethods }.getOrNull()?.forEach { method ->
            if (method.name == METHOD_NAME) found[signature(method)] = method
        }
        runCatching { vmClass.methods }.getOrNull()?.forEach { method ->
            if (method.name == METHOD_NAME) found[signature(method)] = method
        }
        // 精确查找：有些 ROM 过滤了批量查询，但精确查询还能命中。
        for (param in arrayOf<Class<*>>(Class::class.java, String::class.java, Any::class.java)) {
            runCatching { vmClass.getDeclaredMethod(METHOD_NAME, *arrayOf(param)) }
                .onSuccess { found[signature(it)] = it }
            runCatching { vmClass.getMethod(METHOD_NAME, *arrayOf(param)) }
                .onSuccess { found[signature(it)] = it }
        }
        return found.values.toList()
    }

    private fun signature(method: Method): String =
        method.name + method.parameterTypes.joinToString(",") { it.name }

    private fun label(param: Class<*>): String = when {
        param.isArray && param.componentType == Class::class.java -> "Class[]"
        param.isArray && param.componentType == String::class.java -> "String[]"
        param.isArray -> "${param.componentType.simpleName}[]"
        List::class.java.isAssignableFrom(param) -> param.simpleName
        else -> param.simpleName
    }

    private fun invoke(method: Method, runtime: Any, param: Class<*>): String {
        runCatching { method.isAccessible = true }
        return when {
            param.isArray && param.componentType == Class::class.java -> {
                val array = java.lang.reflect.Array.newInstance(Class::class.java, TARGET_CLASSES.size)
                TARGET_CLASSES.forEachIndexed { index, name ->
                    java.lang.reflect.Array.set(array, index, Class.forName(name))
                }
                method.invoke(runtime, array)
                "豁免 ${TARGET_CLASSES.size} 个类"
            }

            param.isArray && param.componentType == String::class.java -> {
                val descriptors = TARGET_CLASSES.map { "L${it.replace('.', '/')};" }
                // 先只豁免需要的类
                val narrow = runCatching { method.invoke(runtime, stringArray(descriptors)) }
                // 再试「全部豁免」："L" 是所有类描述符的前缀
                val wide = runCatching { method.invoke(runtime, stringArray(descriptors + "L")) }
                when {
                    wide.isSuccess -> "豁免 ${descriptors.size} 个类 + 全部前缀（L）"
                    narrow.isSuccess -> "豁免 ${descriptors.size} 个类（全部前缀失败：${rootMessage(wide.exceptionOrNull()!!)}）"
                    else -> throw narrow.exceptionOrNull()!!
                }
            }

            param.isArray -> {
                val component = param.componentType ?: Class::class.java
                val array = java.lang.reflect.Array.newInstance(component, TARGET_CLASSES.size)
                TARGET_CLASSES.forEachIndexed { index, name ->
                    java.lang.reflect.Array.set(array, index, Class.forName(name))
                }
                method.invoke(runtime, array)
                "豁免 ${TARGET_CLASSES.size} 个类（${component.simpleName}[]）"
            }

            List::class.java.isAssignableFrom(param) -> {
                val list = java.util.ArrayList<Any>()
                TARGET_CLASSES.forEach { list.add("L${it.replace('.', '/')};") }
                list.add("L")
                method.invoke(runtime, list)
                "List 形式，${list.size} 项（含全部前缀 L）"
            }

            else -> {
                method.invoke(runtime, java.util.ArrayList<Any>())
                "无参形式"
            }
        }
    }

    private fun stringArray(values: List<String>): Any {
        val array = java.lang.reflect.Array.newInstance(String::class.java, values.size)
        values.forEachIndexed { index, value -> java.lang.reflect.Array.set(array, index, value) }
        return array
    }

    private fun rootMessage(e: Throwable?): String {
        var current = e
        var text = e?.message.orEmpty()
        var depth = 0
        while (current != null && depth < 6) {
            if (!current.message.isNullOrBlank()) text = current.message!!
            current = current.cause
            depth++
        }
        return "${e?.javaClass?.simpleName ?: "?"}: $text".trim()
    }
}
