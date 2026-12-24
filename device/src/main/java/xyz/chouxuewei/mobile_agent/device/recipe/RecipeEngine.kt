package xyz.chouxuewei.mobile_agent.device.recipe

import xyz.chouxuewei.mobile_agent.core.localizedText
import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import xyz.chouxuewei.mobile_agent.core.AgentLog
import xyz.chouxuewei.mobile_agent.core.Recipe
import xyz.chouxuewei.mobile_agent.core.RecipeAction
import xyz.chouxuewei.mobile_agent.core.RecipeController
import xyz.chouxuewei.mobile_agent.core.RecipeDefaults
import xyz.chouxuewei.mobile_agent.core.RecipeStep
import xyz.chouxuewei.mobile_agent.core.RecipeStepException
import xyz.chouxuewei.mobile_agent.device.accessibility.AgentAccessibilityService
import xyz.chouxuewei.mobile_agent.device.accessibility.clickableSelfOrAncestor
import xyz.chouxuewei.mobile_agent.device.accessibility.collectVisibleNodes
import xyz.chouxuewei.mobile_agent.device.accessibility.nodeMatchesAny
import xyz.chouxuewei.mobile_agent.device.accessibility.recycleWindow

/**
 * 操作模板引擎：把常用 App 流程固化为确定性步骤在主屏前台执行，
 * 模型只填参数；某步失败即返回步骤号，供模型从该步起用通用界面操作兜底。
 * 内置模板与自定义模板合流，自定义规则经 persister 回写持久化。
 */
object RecipeEngine : RecipeController {
    private val lock = Any()
    private val _state = MutableStateFlow<List<Recipe>>(RecipeDefaults.recipes())
    override val state: StateFlow<List<Recipe>> = _state.asStateFlow()

    /** 由应用层注入，把自定义模板写回持久化存储。 */
    @Volatile var persister: (suspend (List<Recipe>) -> Unit)? = null

    override fun accessibilityConnected(): Boolean = AgentAccessibilityService.connected != null

    /** 持久化层单向灌入自定义模板；与内置模板合流，不回写。 */
    fun applyPersisted(custom: List<Recipe>) = synchronized(lock) {
        val current = _state.value.filter(Recipe::builtin)
        _state.value = current + custom.filter { item -> item.id.isNotBlank() }
    }

    override suspend fun add(recipe: Recipe) = mutate { current ->
        require(recipe.id.isNotBlank() && recipe.id !in current.map { it.id }) {
            localizedText("模板 ID 已存在或无效", "The recipe ID already exists or is invalid.")
        }
        require(current.count { !it.builtin } < Recipe.MAX_CUSTOM) {
            localizedText("自定义模板不能超过 ${Recipe.MAX_CUSTOM} 条", "At most ${Recipe.MAX_CUSTOM} custom recipes are allowed.")
        }
        current + recipe.copy(builtin = false)
    }

    override suspend fun remove(recipeId: String) = mutate { current ->
        val target = current.firstOrNull { it.id == recipeId }
        require(target != null) { localizedText("找不到这个模板", "No such recipe.") }
        require(!target.builtin) { localizedText("内置模板只能停用不能删除", "Built-in recipes cannot be removed.") }
        current.filterNot { it.id == recipeId }
    }

    override suspend fun runRecipe(recipeId: String, params: Map<String, String>): List<String> {
        val recipe = _state.value.firstOrNull { it.id == recipeId }
            ?: throw IllegalArgumentException(localizedText("找不到这个模板", "No such recipe."))
        // 缺参数时占位符会原样留在步骤里，“{message}” 这样的字样会被当成正文发给联系人。
        val missing = recipe.params.filterNot(params::containsKey)
        require(missing.isEmpty()) {
            localizedText("缺少模板参数：${missing.joinToString()}", "Missing recipe parameters: ${missing.joinToString()}")
        }
        return run(recipe, params)
    }

    private suspend fun mutate(transform: (List<Recipe>) -> List<Recipe>) {
        val updated = synchronized(lock) {
            val next = transform(_state.value)
            _state.value = next
            next
        }
        runCatching { persister?.invoke(updated.filterNot(Recipe::builtin)) }
            .onFailure { AgentLog.e("Recipe", it) { "操作模板保存失败" } }
    }

    /**
     * 顺序执行模板步骤；返回每步执行记录。
     * 失败抛出 RecipeStepException，携带步骤序号，供调用方定位后兜底。
     */
    suspend fun run(recipe: Recipe, params: Map<String, String>): List<String> {
        val service = AgentAccessibilityService.connected
            ?: throw RecipeStepException(-1, localizedText("无障碍服务未连接，无法执行操作模板", "The accessibility service is not connected; recipes cannot run."))
        val log = mutableListOf<String>()
        recipe.steps.forEachIndexed { index, step ->
            currentCoroutineContext().ensureActive()
            val resolved = resolve(step, params)
            try {
                executeStep(service, resolved)
            } catch (cancelled: CancellationException) {
                // 停止任务不是步骤失败；吞掉它会让可选步骤被跳过、后面的点击和输入继续执行。
                throw cancelled
            } catch (error: Exception) {
                if (step.optional) {
                    log += "步骤 ${index + 1} 跳过（可选）：${error.message}"
                } else throw RecipeStepException(index, error.message ?: localizedText("步骤失败", "Step failed"))
            }
            if (log.size <= index) log += "步骤 ${index + 1} 完成：${describe(resolved)}"
        }
        return log
    }

    private fun resolve(step: RecipeStep, params: Map<String, String>): RecipeStep {
        fun substitute(value: String) = params.entries.fold(value) { acc, (k, v) -> acc.replace("{$k}", v) }
        return step.copy(
            texts = step.texts.map(::substitute),
            text = step.text?.let(::substitute),
            packageName = step.packageName?.let(::substitute),
        )
    }

    private suspend fun executeStep(service: AgentAccessibilityService, step: RecipeStep) {
        when (step.action) {
            RecipeAction.LAUNCH -> {
                val intent = service.packageManager.getLaunchIntentForPackage(step.packageName!!)
                    ?: throw RecipeStepException(-1, localizedText("目标应用未安装", "The target app is not installed."))
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                service.startActivity(intent)
            }
            RecipeAction.WAIT_TEXT -> waitFor(service, step) { nodes ->
                nodes.any { nodeMatchesAny(it, step.texts) }
            }
            RecipeAction.TAP_TEXT -> waitFor(service, step) { nodes ->
                // 同一文字常先出现在标题里，再出现在按钮上；逐个尝试，直到找到能点的那个。
                val hit = nodes.filter { nodeMatchesAny(it, step.texts) }
                    .firstNotNullOfOrNull { clickableSelfOrAncestor(it, nodes) } ?: return@waitFor false
                if (!hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) tapAt(service, hit)
                true
            }
            // 上一步点击后输入框所在的页面通常还没打开，与文本步骤一样按 timeoutMs 等待。
            RecipeAction.INPUT_TEXT -> waitFor(service, step) { nodes ->
                val editable = nodes.filter { it.isEditable && it.isEnabled }
                val target = editable.firstOrNull { it.isFocused } ?: editable.firstOrNull() ?: return@waitFor false
                check(target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, step.text!!.take(2000))
                })) { localizedText("目标应用不支持节点文本输入", "The target app does not support node-based text input.") }
                true
            }
            RecipeAction.BACK -> check(service.globalAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
                localizedText("返回动作被系统拒绝", "The Back action was rejected.")
            }
            RecipeAction.SLEEP -> delay(step.timeoutMs)
        }
    }

    /** 轮询界面直到条件满足或超时；每轮重新读取窗口节点。 */
    private suspend fun waitFor(
        service: AgentAccessibilityService,
        step: RecipeStep,
        predicate: suspend (MutableList<AccessibilityNodeInfo>) -> Boolean,
    ) = withContext(Dispatchers.Default) {
        val deadline = SystemClock.uptimeMillis() + step.timeoutMs
        do {
            val windows = service.windows
            for (window in windows) {
                val root = window.root
                window.recycle()
                if (root == null) continue
                val nodes = mutableListOf<AccessibilityNodeInfo>()
                try {
                    // 悬浮助手会显示用户的原话，其中往往正好包含要查找的文字，不能在自己的窗口里匹配。
                    if (root.packageName?.toString() == service.packageName) continue
                    collectVisibleNodes(root, nodes, 400)
                    if (predicate(nodes)) return@withContext
                } finally {
                    recycleWindow(root, nodes)
                }
            }
            currentCoroutineContext().ensureActive()
            delay(300)
        } while (SystemClock.uptimeMillis() < deadline)
        throw RecipeStepException(-1, when (step.action) {
            RecipeAction.INPUT_TEXT -> localizedText("当前界面没有可编辑输入框", "No editable field on screen.")
            else -> localizedText("等待超时：${step.texts.firstOrNull()}", "Timed out waiting for: ${step.texts.firstOrNull()}")
        })
    }

    /** 节点不可点击时按边界中心注入点击手势兜底。 */
    private suspend fun tapAt(service: AgentAccessibilityService, node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        service.tapAt(Display.DEFAULT_DISPLAY, bounds.centerX(), bounds.centerY(), 60)
    }

    private fun describe(step: RecipeStep): String = when (step.action) {
        RecipeAction.LAUNCH -> "启动 ${step.packageName}"
        RecipeAction.WAIT_TEXT -> "等待「${step.texts.firstOrNull()}」"
        RecipeAction.TAP_TEXT -> "点击「${step.texts.firstOrNull()}」"
        RecipeAction.INPUT_TEXT -> "输入文本"
        RecipeAction.BACK -> "按返回"
        RecipeAction.SLEEP -> "等待 ${step.timeoutMs}ms"
    }
}
