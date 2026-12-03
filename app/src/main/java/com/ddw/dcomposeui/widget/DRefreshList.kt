package com.ddw.dcomposeui.widget

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ddw.dcomposeui.theme.AppColors
import com.ddw.dcomposeui.theme.AppComposeTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

// ============================================================================
// 整体原理（先看这里，后面代码就好懂了）
// ----------------------------------------------------------------------------
// 1) 一个用 px 表示的拖动偏移量 offset：
//      offset > 0 表示顶部下拉（露出「头部」刷新指示器）
//      offset < 0 表示底部上拉（露出「尾部」加载指示器）
//      offset = 0 表示正常状态，列表正常滚动
// 2) 布局：用一个 Box 叠三层——头部(顶)、尾部(底)、列表(中间)。
//      三层都根据 offset 做位移(Modifier.offset)，营造「整体被拖动」的效果。
// 3) 手势：给 Box 挂一个 NestedScrollConnection。列表(LazyColumn)是「内层滚动」，
//      它滚不动(到顶/到底)后剩余的手指位移会「冒泡」给这个 connection，
//      我们就用这部分剩余位移去改变 offset，从而把头/尾拖出来。
//      三个回调各司其职：
//        onPreScroll  ：滑动「之前」——头/尾已经拉出来时，反向滑动先把它收回去
//        onPostScroll ：滑动「之后」——列表到边界后剩余的位移，拿来拉出头/尾(带阻尼)
//        onPreFling   ：松手(惯性滑动开始)——判断是否越过阈值，越过就触发刷新/加载
// 4) 触发后指示器要「保持」：不是我们自己维持，而是业务把 isRefreshing / isLoadingMore
//      置 true，我们用 LaunchedEffect 监听：true 就把 offset 定在指示器高度；
//      业务加载完置回 false，我们再用动画把 offset 收回 0。
//      从「触发回调」到「业务把状态置 true」之间有空窗期，用 pendingRefresh /
//      pendingLoadMore 占位：空窗期内不响应手势，且带超时兜底（见下面 5）。
// 5) 业务可能根本不接管本次触发（典型：上一次请求还在跑，业务直接 return）。
//      此时 isRefreshing 永远不会变 true，若不处理指示器会永久停在指示器高度。
//      所以 pending 期间最多等 PendingTakeoverTimeoutMs，超时就把指示器收回。
// 6) 上拉加载完成收回时：若只是把 offset 弹回 0，列表会整体「下移」回原位，把刚加载的
//      新数据顶出屏幕。所以收回的每一帧会同步滚动列表抵消这段位移，让新数据可见。
// 7) 性能约定：offset 是 State，但「只允许在 Modifier.offset 的 lambda 和 derivedStateOf
//      里读」。组合作用域里一旦直接读它，拖动期间每帧都会重组整个组件（连带 LazyColumn
//      的 modifier 实例每帧都变、无法跳过重组）。按这个约定写，拖动全程只走布局阶段，
//      零重组；只有「是否跨过阈值」这类布尔量跳变时才重组一小块文案。
// ============================================================================

/** 头/尾指示器的展示高度（刷新中/加载中时 offset 会停在这个高度）；参考 ClassicsHeader 取较舒展的 60dp 以容纳两行文案 */
private val IndicatorHeight = 60.dp

/** 触发刷新/加载的下拉/上拉阈值（拖动超过它松手才会触发） */
private val TriggerHeight = 50.dp

/** 最大可拖动距离（再怎么拉也不超过它，避免拉飞） */
private val MaxDrag = 100.dp

/** 拖拽阻尼系数：手指位移只有一半转成 offset，手感更「跟手带阻力」 */
private const val DragResistance = 0.5f

/**
 * 触发回调后等待业务接管（把 isRefreshing/isLoadingMore 置 true）的宽限期。
 * 超时视为业务忽略了本次触发，收回指示器；即便业务在超时后才置 true，也会被 LaunchedEffect 重新拉出来，不会丢状态。
 */
private const val PendingTakeoverTimeoutMs = 600L

/** 偏移量动画曲线：按 px 位移走固定时长，比 spring 的长尾更可控（长尾会让收回阶段多跑几十帧无效补偿滚动） */
private val OffsetAnimSpec: AnimationSpec<Float> = tween(durationMillis = 250, easing = FastOutSlowInEasing)

/**
 * 类描述：DRefreshList 的拖动偏移量持有者。
 * 偏移量本身是同步可写的 State：手势回调里「取消动画 + 写值」在同一行同步完成，
 * 不经过协程调度。这一点是刻意的——高刷屏下手势回调可能在一帧内连续触发多次，
 * 若写值是异步的（launch 后再 snapTo），后一次回调会读到还没落地的旧值，
 * 算出的目标丢掉上一次的增量，表现为拖动丢位移、跟手发虚，甚至在快速反向滑动
 * 越过 0 点时把正负方向判断错，让指示器卡在半空。
 * 动画跑在一个记名 Job 里，手势用 Job.cancel() 同步抢占（cancel 后动画协程在下一个
 * withFrameNanos 恢复点直接抛出，不会再写偏移量），保证「手指永远赢」。
 *
 * 创建人：吴冬冬
 *
 * 创建时间：2026/08/30 16:35
 */
private class DragOffsetState {
    private val offset = mutableFloatStateOf(0f)

    /** 当前正在跑的偏移量动画，供手势/新动画同步抢占 */
    private var animJob: Job? = null

    /** 当前偏移量(px)：>0 头部露出，<0 尾部露出，=0 正常。只在 Modifier.offset / derivedStateOf 中读，详见文件头注释第 7 条 */
    val value: Float get() = offset.floatValue

    /** 手势同步写入：先取消正在跑的动画，再落值 */
    fun dragTo(target: Float) {
        animJob?.cancel()
        animJob = null
        offset.floatValue = target
    }

    /**
     * 动画到目标偏移。会抢占上一个未结束的动画；自身也可被手势抢占（此时抛出取消异常，由调用方协程自然结束）。
     * @param onDelta 每帧的位移增量回调，供上拉加载收回时同步滚动列表抵消位移
     */
    suspend fun animateTo(target: Float, onDelta: ((Float) -> Unit)? = null) {
        coroutineScope {
            val self = coroutineContext[Job]
            animJob?.cancel()
            animJob = self
            try {
                var prev = offset.floatValue
                animate(
                    initialValue = prev,
                    targetValue = target,
                    animationSpec = OffsetAnimSpec
                ) { v, _ ->
                    offset.floatValue = v
                    val delta = v - prev
                    prev = v
                    if (delta != 0f) onDelta?.invoke(delta)
                }
            } finally {
                if (animJob === self) animJob = null
            }
        }
    }
}

/**
 * 组件描述：纯 Compose 的「下拉刷新 + 上拉加载」列表，仿 SmartRefresh ClassicsHeader/Footer 的拖动 + 文案效果。
 * 通过自定义 NestedScrollConnection 处理列表越界后的剩余拖动：顶部下拉露出头部、底部上拉露出尾部，
 * 松手超过阈值触发刷新/加载；期间保持指示器，业务把 isRefreshing/isLoadingMore 置回 false 后自动收起。
 * 无任何 Android View 依赖。
 *
 * @param isRefreshing 是否正在刷新（业务侧控制；true 时保持头部指示器）
 * @param onRefresh 下拉刷新回调（内部需把 isRefreshing 置 true，加载完置 false；若本次被业务忽略，指示器会在宽限期后自动收回）
 * @param onLoadMore 上拉加载回调（约定同 onRefresh）
 * @param isLoadingMore 是否正在加载更多（true 时保持尾部指示器）
 * @param noMoreData 是否没有更多数据（列表底部常驻展示「没有更多数据了」，且不再响应上拉加载）
 * @param enableRefresh 是否允许下拉刷新（运行时置 false 会把已露出的头部收回）
 * @param enableLoadMore 是否允许上拉加载（运行时置 false 会把已露出的尾部收回）
 * @param isEmpty 是否为空数据（展示空布局；仍保留下拉刷新能力，但会屏蔽上拉加载。注意此时 content 不会被执行）
 * @param emptyContent 自定义空布局（默认「暂无数据」；首次加载中不展示，避免与刷新指示器同时出现）
 * @param content 列表内容（LazyListScope，调用方用 items 添加）
 */
@Composable
fun DRefreshList(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    modifier: Modifier = Modifier,
    isLoadingMore: Boolean = false,
    noMoreData: Boolean = false,
    enableRefresh: Boolean = true,
    enableLoadMore: Boolean = true,
    listState: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    isEmpty: Boolean = false,
    emptyContent: @Composable () -> Unit = { DefaultListEmpty() },
    content: LazyListScope.() -> Unit
) {
    // dp 转 px：手势/布局计算都用 px（手指位移的单位就是 px）
    val density = LocalDensity.current
    val indicatorPx = with(density) { IndicatorHeight.toPx() }
    val triggerPx = with(density) { TriggerHeight.toPx() }
    val maxDragPx = with(density) { MaxDrag.toPx() }

    // 核心状态：拖动偏移量(px)。>0 头部，<0 尾部，=0 正常。
    val dragOffset = remember { DragOffsetState() }
    // onPreFling 里触发刷新后的「稳定到指示器高度」动画要放到这个 scope 跑，
    // 不能直接在 onPreFling 里 await：它随后会被 LaunchedEffect(isRefreshing) 抢占取消，
    // 取消异常会顺着 onPreFling 抛回 scrollable 的 fling 协程。
    val scope = rememberCoroutineScope()

    // 已触发回调、业务状态还没回传的空窗期标记。期间不响应手势，否则用户能在触发瞬间把指示器推回去
    val pendingRefresh = remember { mutableStateOf(false) }
    val pendingLoadMore = remember { mutableStateOf(false) }

    // 上次刷新完成时间(毫秒)，0 表示本次会话还没刷新过
    val lastRefreshTime = remember { mutableLongStateOf(0L) }
    // SimpleDateFormat 复用一个实例（只在主线程的组合中使用，不存在线程安全问题）
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    val lastUpdateText = remember(lastRefreshTime.longValue) {
        val time = lastRefreshTime.longValue
        if (time <= 0L) "暂无更新记录" else "上次更新 " + timeFormat.format(Date(time))
    }

    // connection 是 remember 出来的「长期对象」，跨重组复用；
    // 但它内部要用到 isRefreshing 等会变化的值，直接闭包捕获会「过期」（拿到旧值）。
    // 用 rememberUpdatedState 包一层：对象不变，但每次重组把最新值写进去，闭包里读的就是最新值。
    val curOnRefresh by rememberUpdatedState(onRefresh)
    val curOnLoadMore by rememberUpdatedState(onLoadMore)
    val curRefreshing by rememberUpdatedState(isRefreshing)
    val curLoadingMore by rememberUpdatedState(isLoadingMore)
    val curNoMore by rememberUpdatedState(noMoreData)
    val curEnableRefresh by rememberUpdatedState(enableRefresh)
    val curEnableLoadMore by rememberUpdatedState(enableLoadMore)
    val curIsEmpty by rememberUpdatedState(isEmpty)

    // 「是否已拖过阈值」单独做成 derivedState：只有布尔量跳变时才重组头/尾那一小块文案，
    // 拖动过程中的其余每一帧都不触发重组
    val headerReleaseReady = remember(dragOffset, triggerPx) {
        derivedStateOf { dragOffset.value >= triggerPx }
    }
    val footerReleaseReady = remember(dragOffset, triggerPx) {
        derivedStateOf { -dragOffset.value >= triggerPx }
    }

    // 监听「刷新状态」：开始刷新→把头部稳定在指示器高度；刷新结束→动画收回 0。
    // 刷新开始时无条件回到 indicatorPx：手指可能拖到比指示器更远的位置(如 80px)就松手，
    // 若不复位，刷新期间头部区域会一直被拉大。
    LaunchedEffect(isRefreshing) {
        if (isRefreshing) {
            dragOffset.animateTo(indicatorPx)
        } else if (dragOffset.value > 0f) {
            // 头部仍展开却已不在刷新，说明本次刷新刚结束，记录时间供「上次更新」展示
            lastRefreshTime.longValue = System.currentTimeMillis()
            dragOffset.animateTo(0f)
        }
    }
    // 监听「加载状态」：逻辑同上，方向相反（尾部是负方向）。
    LaunchedEffect(isLoadingMore) {
        if (isLoadingMore) {
            dragOffset.animateTo(-indicatorPx)
        } else if (dragOffset.value < 0f) {
            // 加载完成：若只是把 offset 弹回 0，列表会整体「下移」回原位，
            // 刚加载出来的新数据仍停在屏幕外下方，用户会误以为没有更多数据。
            // 处理：回弹的每一帧让列表同步「向后滚动」相同距离，抵消这段下移，
            // 从而把新内容顶上来显示，明确告诉用户「后面还有数据」。
            // 这里 delta 为正（offset 从 -indicatorPx 回到 0），而 ScrollScope.scrollBy 正值
            // 表示内容上移（与 dispatchRawDelta 的符号约定相反），方向正好抵消。
            // 若新数据不足这段距离，scrollBy 滚到底自动停住，不会异常。
            listState.scroll {
                dragOffset.animateTo(0f) { delta -> scrollBy(delta) }
            }
        }
    }

    // 触发回调后的兜底：等业务把状态置 true 接管指示器，超时就收回（业务可能因并发校验直接忽略本次触发）。
    // 注意顺序：必须先把指示器收回再清 pending 标记。清标记会让下面的 snapshotFlow 再发射一次，
    // collectLatest 随即取消当前块，若收回动画排在后面就会被这次取消打断，偏移量停在半路。
    LaunchedEffect(dragOffset) {
        snapshotFlow { pendingRefresh.value }.collectLatest { pending ->
            if (!pending) return@collectLatest
            val taken = withTimeoutOrNull(PendingTakeoverTimeoutMs) {
                snapshotFlow { curRefreshing }.first { it }
            } != null
            if (!taken && dragOffset.value > 0f) dragOffset.animateTo(0f)
            pendingRefresh.value = false
        }
    }
    LaunchedEffect(dragOffset) {
        snapshotFlow { pendingLoadMore.value }.collectLatest { pending ->
            if (!pending) return@collectLatest
            val taken = withTimeoutOrNull(PendingTakeoverTimeoutMs) {
                snapshotFlow { curLoadingMore }.first { it }
            } != null
            if (!taken && dragOffset.value < 0f) dragOffset.animateTo(0f)
            pendingLoadMore.value = false
        }
    }

    // 运行时关掉刷新/加载能力时，把已经露出的指示器收回，避免它留在屏幕上却不再有任何响应
    LaunchedEffect(enableRefresh) {
        if (!enableRefresh && dragOffset.value > 0f) dragOffset.animateTo(0f)
    }
    LaunchedEffect(enableLoadMore) {
        if (!enableLoadMore && dragOffset.value < 0f) dragOffset.animateTo(0f)
    }

    // 自定义嵌套滚动连接：拦截列表越界后的滚动，用来驱动 offset。
    // key 带上三个 px 尺寸：系统字体缩放、折叠屏形态切换会改变 density，
    // 不重建的话闭包里会一直用旧的阈值算触发条件。
    val connection = remember(dragOffset, scope, indicatorPx, triggerPx, maxDragPx) {
        object : NestedScrollConnection {

            /** 指示器是否正由状态维持（进行中或等待业务接管），此时手势不得改动偏移量 */
            private val isHeld: Boolean
                get() = curRefreshing || curLoadingMore || pendingRefresh.value || pendingLoadMore.value

            /**
             * 把手指位移按阻尼换算成目标偏移并夹取范围，只声明消费「真正生效」的那部分。
             * 已经拖到上限时 applied 为 0，就不消费、把位移交还外层，
             * 否则组件嵌在可滚动容器里时会把滚动事件吞掉，外层滚不动。
             *
             * @param resistance 阻尼系数，收回阶段传 1f 表示 1:1 跟手
             */
            private fun applyDrag(dy: Float, min: Float, max: Float, resistance: Float): Offset {
                val cur = dragOffset.value
                val target = (cur + dy * resistance).coerceIn(min, max)
                val applied = target - cur
                // 已到边界，一点都吃不下，交还外层
                if (applied == 0f) return Offset.Zero
                // 同步落值：下一次回调(可能就在同一帧)读到的就是最新偏移量，不会丢增量
                dragOffset.dragTo(target)
                // 换算回「手指位移」口径再上报，口径要和入参 dy 一致
                return Offset(0f, applied / resistance)
            }

            /**
             * 滑动「发生前」被调用。available = 本次手指想滚动的量（y 正=向下，负=向上）。
             * 作用：如果头/尾已经拉出来了(offset≠0)，反向滑动时「优先把它收回去」，
             * 而不是让列表先滚。收回阶段 1:1 跟手，不加阻尼。
             */
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // 只处理手指拖动，惯性/程序滚动不处理
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                // 指示器正被维持：不许收回，列表照常滚动
                if (isHeld) return Offset.Zero
                val dy = available.y
                val cur = dragOffset.value
                // 头部已露出(cur>0) 且手指向上(dy<0)：先把头部往回收（收到 0 为止）
                if (cur > 0f && dy < 0f) {
                    return applyDrag(dy, 0f, maxDragPx, 1f)
                }
                // 尾部已露出(cur<0) 且手指向下(dy>0)：先把尾部往回收
                if (cur < 0f && dy > 0f) {
                    return applyDrag(dy, -maxDragPx, 0f, 1f)
                }
                return Offset.Zero // 其余情况不消费，交给列表正常滚动
            }

            /**
             * 滑动「发生后」被调用。consumed=列表已消费的量，available=列表没消费完的「剩余量」。
             * 列表滚到顶还继续下拉，或滚到底还继续上拉，剩余量就会出现在这里——正好拿来拉头/尾。
             */
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (isHeld) return Offset.Zero
                val dy = available.y
                // 到顶后继续下拉(dy>0)：拉出头部
                if (dy > 0f && curEnableRefresh) {
                    return applyDrag(dy, 0f, maxDragPx, DragResistance)
                }
                // 到底后继续上拉(dy<0)：拉出尾部。
                // 空数据态要屏蔽：空列表用一个撑满视口的 item 占位，手势照样会冒泡到这里，
                // 放开就会在没有第一页数据的情况下去请求第二页。
                if (dy < 0f && curEnableLoadMore && !curNoMore && !curIsEmpty) {
                    return applyDrag(dy, -maxDragPx, 0f, DragResistance)
                }
                return Offset.Zero
            }

            /**
             * 松手时（惯性滑动开始前）被调用。这里做「释放判定」：
             *   头部拉过阈值 → 触发 onRefresh；尾部拉过阈值 → 触发 onLoadMore；都先把偏移稳定到指示器高度
             *   没过阈值    → 用动画把 offset 弹回 0
             * 只要当前有拖动偏移，就返回 available（把这段惯性速度「吃掉」），避免列表接着甩动。
             */
            override suspend fun onPreFling(available: Velocity): Velocity {
                // 指示器正被维持时直接放手：偏移量归 LaunchedEffect 管，这里一碰就会把
                // 还在刷新/加载中的指示器提前收回去，而 LaunchedEffect 的 key 没变不会再拉回来。
                // 不消费速度(返回 Zero)，让列表在刷新期间保留正常的惯性滑动。
                if (isHeld) return Velocity.Zero
                val cur = dragOffset.value
                if (cur > 0f) {
                    if (cur >= triggerPx && curEnableRefresh) {
                        // 先占位再回调：业务置 true 之前的这段空窗期里手势不能再动偏移量
                        pendingRefresh.value = true
                        curOnRefresh()
                        scope.launch { dragOffset.animateTo(indicatorPx) }
                    } else {
                        dragOffset.animateTo(0f) // 没过阈值，弹回
                    }
                    return available
                }
                if (cur < 0f) {
                    if (-cur >= triggerPx && curEnableLoadMore && !curNoMore && !curIsEmpty) {
                        pendingLoadMore.value = true
                        curOnLoadMore()
                        scope.launch { dragOffset.animateTo(-indicatorPx) }
                    } else {
                        dragOffset.animateTo(0f)
                    }
                    return available
                }
                return Velocity.Zero // 没有拖动偏移，正常惯性交给列表
            }
        }
    }

    // 外层容器：clipToBounds 裁掉超出边界的头/尾；nestedScroll 挂上我们的连接。
    Box(
        modifier = modifier
            .clipToBounds()
            .nestedScroll(connection)
    ) {
        // 头/尾常驻组合，靠位移移出可视区（偏移量只在下面的 offset lambda 里读，拖动期间不重组）。
        // 头部靠顶部对齐(TopCenter)，默认它的 y 从 0 开始（即紧贴顶部可见），
        // 整体上移一个指示器高度后：offset=0 → 完全藏在上方；offset=indicator → 完全露出。
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(IndicatorHeight)
                .offset { IntOffset(0, (dragOffset.value - indicatorPx).roundToInt()) },
            contentAlignment = Alignment.Center
        ) {
            RefreshHeaderContent(
                refreshing = isRefreshing,
                releaseReady = headerReleaseReady,
                lastUpdateText = lastUpdateText
            )
        }

        // 尾部靠底部对齐(BottomCenter)，默认紧贴底部可见，整体下移一个指示器高度后：
        // offset=0 → 藏在下方；offset=-indicator → 完全露出。
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(IndicatorHeight)
                .offset { IntOffset(0, (indicatorPx + dragOffset.value).roundToInt()) },
            contentAlignment = Alignment.Center
        ) {
            LoadFooterContent(
                loading = isLoadingMore,
                releaseReady = footerReleaseReady
            )
        }

        // —— 列表内容：整体跟随 offset 位移，营造「被一起拖动」的感觉 ——
        // off>0 向下移露出头部；off<0 向上移露出尾部；off=0 正常。
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .offset { IntOffset(0, dragOffset.value.roundToInt()) },
            contentPadding = contentPadding,
            verticalArrangement = verticalArrangement
        ) {
            if (isEmpty) {
                // 空数据：用一个占满视口的 item 承载空布局，
                // 这样 LazyColumn 仍是可滚动的父容器，空态下依然能下拉刷新
                item(key = "__empty__") {
                    Box(
                        modifier = Modifier.fillParentMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        // 首次加载（无数据且正在刷新）不出空态文案，避免「暂无数据」和刷新指示器同时出现
                        if (!isRefreshing) emptyContent()
                    }
                }
            } else {
                content()
                // 没有更多数据：列表底部常驻提示，正常滚动到底即可看到，无需再上拉
                if (noMoreData) {
                    item(key = "__no_more_footer__") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(text = "没有更多数据了", color = AppColors.BasicThree, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 组件描述：默认空布局——居中「暂无数据」
 */
@Composable
private fun DefaultListEmpty() {
    Text(text = "暂无数据", color = AppColors.BasicThree, fontSize = 14.sp)
}

/**
 * 组件描述：下拉刷新头部内容。三种态：
 * 下拉中(箭头朝下) / 释放态(箭头朝上) / 刷新中(转圈)。
 * 布局仿 ClassicsHeader：左侧图标 + 右侧两行文案（状态文案在上、上次更新时间在下）。
 *
 * @param releaseReady 是否已拖过阈值（松手即触发）。传 State 而不是 Boolean，
 * 是为了把订阅点收在本函数内部，拖动时只有这一小块在阈值跳变的那一帧重组
 * @param lastUpdateText 上次更新时间文案（如「上次更新 07-14 10:30」）
 */
@Composable
private fun RefreshHeaderContent(
    refreshing: Boolean,
    releaseReady: State<Boolean>,
    lastUpdateText: String
) {
    val ready by releaseReady
    // 仿 SmartRefresh ClassicsHeader：左侧图标 + 右侧一列两行（标题在上、上次更新时间在下），整体水平居中
    Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (refreshing) {
            // 刷新中：仿 ProgressDrawable 的 12 段渐变旋转指示器
            SmartProgressIndicator(color = AppColors.BasicTwo, modifier = Modifier.size(20.dp))
        } else {
            // 箭头：下拉时朝下(0°)，拖过阈值时旋转到朝上(180°)
            SmartArrow(
                color = AppColors.BasicTwo,
                modifier = Modifier
                    .size(20.dp)
                    .rotate(if (ready) 180f else 0f)
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = when {
                    refreshing -> "正在刷新..."
                    ready -> "释放立即刷新"
                    else -> "下拉可以刷新"
                },
                color = AppColors.BasicTwo,
                fontSize = 15.sp
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = lastUpdateText,
                color = AppColors.BasicThree,
                fontSize = 12.sp
            )
        }
    }
}

/**
 * 组件描述：上拉加载尾部内容。加载中(转圈) / 上拉中(箭头朝上) / 释放态(箭头朝下)。
 * 这里不做「没有更多数据」态：该文案由列表底部常驻项负责，尾部再出一份会在「加载完这页刚好没有更多」
 * 的收回瞬间同屏重复展示。
 *
 * @param releaseReady 是否已拖过阈值（松手即触发），传 State 的原因同头部
 */
@Composable
private fun LoadFooterContent(loading: Boolean, releaseReady: State<Boolean>) {
    val ready by releaseReady
    // 仿 SmartRefresh ClassicsFooter：图标 + 单行文案、水平居中；配色/字号/图标尺寸与头部保持一致
    Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (loading) {
            SmartProgressIndicator(color = AppColors.BasicTwo, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(text = "正在加载...", color = AppColors.BasicTwo, fontSize = 15.sp)
        } else {
            // 箭头：上拉时朝上(180°)，拖过阈值时旋转到朝下(0°)
            SmartArrow(
                color = AppColors.BasicTwo,
                modifier = Modifier
                    .size(20.dp)
                    .rotate(if (ready) 0f else 180f)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = if (ready) "释放立即加载" else "上拉加载更多",
                color = AppColors.BasicTwo,
                fontSize = 15.sp
            )
        }
    }
}

/**
 * 组件描述：仿 SmartRefresh ArrowDrawable 的箭头，用 Canvas 复刻，保证与项目其它下拉刷新箭头样式一致。
 * 默认绘制「朝下」的粗箭头（竖杆 + V 形头），朝向由外部 Modifier.rotate 控制（0°朝下 / 180°朝上）。
 */
@Composable
private fun SmartArrow(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val lineWidth = w * 30f / 225f            // 杆宽与 45° 斜边补偿，比例取自原 Drawable
        val vector1 = lineWidth * 0.70710678f
        val vector2 = lineWidth / 0.70710678f
        // 从箭尖出发沿「左翼 → 竖杆 → 右翼」一圈闭合
        val path = Path().apply {
            moveTo(w / 2f, h)
            lineTo(0f, h / 2f)
            lineTo(vector1, h / 2f - vector1)
            lineTo(w / 2f - lineWidth / 2f, h - vector2 - lineWidth / 2f)
            lineTo(w / 2f - lineWidth / 2f, 0f)
            lineTo(w / 2f + lineWidth / 2f, 0f)
            lineTo(w / 2f + lineWidth / 2f, h - vector2 - lineWidth / 2f)
            lineTo(w - vector1, h / 2f - vector1)
            lineTo(w, h / 2f)
            close()
        }
        drawPath(path = path, color = color)
    }
}

/**
 * 组件描述：仿 SmartRefresh ProgressDrawable 的加载指示器，用 Canvas 复刻。
 * 12 段「胶囊条」环形排布、透明度递增，整体按 30° 步进旋转，形成 iOS 风格的转圈效果。
 */
@Composable
private fun SmartProgressIndicator(color: Color, modifier: Modifier = Modifier) {
    // 无限旋转：0→12 对应 12 个 30° 步进位置，线性循环（每格约 83ms，一圈 1s）
    val transition = rememberInfiniteTransition(label = "smart_progress")
    val step by transition.animateFloat(
        initialValue = 0f,
        targetValue = 12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "smart_progress_step"
    )
    Canvas(modifier = modifier) {
        val w = size.width
        val r = max(1f, w / 22f)          // 胶囊粗细的一半 / 端头半径（与原 Drawable 比例一致）
        val cx = w / 2f
        val cy = size.height / 2f
        // 尺寸被压到极小时 rInner 会算成负数，胶囊会穿过圆心翻到对侧，这里兜底夹到 0
        val rInner = (cx - 5 * r).coerceAtLeast(0f)
        val rOuter = (cx - r).coerceAtLeast(rInner)
        val baseDeg = (step.toInt() % 12) * 30    // 当前整体旋转角（30° 步进）
        for (i in 0 until 12) {
            // 第 i 段透明度：(i+5)*17，最大截断到 255（与原 Drawable 一致），形成渐隐拖尾
            val segColor = color.copy(alpha = ((i + 5) * 17).coerceAtMost(255) / 255f)
            val rad = Math.toRadians((baseDeg + 30 * (i + 1)).toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            // 用圆头粗线画胶囊：两端自动生成半圆，等效「两端圆 + 中间矩形」
            drawLine(
                color = segColor,
                start = Offset(cx + rInner * c, cy + rInner * s),
                end = Offset(cx + rOuter * c, cy + rOuter * s),
                strokeWidth = 2 * r,
                cap = StrokeCap.Round
            )
        }
    }
}

@Preview(name = "有数据", showBackground = true, widthDp = 360, heightDp = 260)
@Composable
private fun DRefreshListPreview() {
    AppComposeTheme {
        DRefreshList(isRefreshing = false, onRefresh = {}, onLoadMore = {}) {
            items(10) { index ->
                Column {
                    Text(
                        text = "第 ${index + 1} 条数据",
                        color = AppColors.BasicOne,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    )
                    HorizontalDivider(color = AppColors.DividerColor)
                }
            }
        }
    }
}

@Preview(name = "刷新中", showBackground = true, widthDp = 360, heightDp = 260)
@Composable
private fun DRefreshListRefreshingPreview() {
    AppComposeTheme {
        DRefreshList(isRefreshing = true, onRefresh = {}, onLoadMore = {}) {
            items(6) { index ->
                Text(
                    text = "第 ${index + 1} 条数据",
                    color = AppColors.BasicOne,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                )
            }
        }
    }
}

@Preview(name = "空数据", showBackground = true, widthDp = 360, heightDp = 200)
@Composable
private fun DRefreshListEmptyPreview() {
    AppComposeTheme {
        DRefreshList(isRefreshing = false, onRefresh = {}, onLoadMore = {}, isEmpty = true) {}
    }
}
