package com.chatlens.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private data class HelpSection(
    val title: String,
    val bullets: List<String>,
    val showAccessibilityActions: Boolean = false,
)

private val HELP_SECTIONS = listOf(
    HelpSection(
        title = "防风控与免无障碍用法（推荐）",
        bullets = listOf(
            "部分银行、微信支付与支付宝会检测常驻开启的第三方无障碍服务或悬浮覆盖层，可能导致转账提示风控。",
            "推荐关闭系统无障碍，平时也不常驻悬浮球：需要读聊时下拉状态栏点「屏语悬浮球」快捷开关（可在首页一键添加）秒开，用完在结果面板点「关球」；同时默认开启「息屏自动关球」与「空闲 5 分钟自动关球」，避免忘记关闭触发风控。",
            "更彻底的零悬浮窗用法：在微信/聊天软件里直接截系统滚动长图，点「分享 → 用屏语分析聊天」，或在首页点「导入截图分析」。多张截图会按时间自动从早到晚排序，长图均匀带重叠切分并保留最新消息，结果页支持「复制并返回」秒回微信与「删相册原图」一键清理。",
        ),
    ),
    HelpSection(
        title = "快速上手",
        bullets = listOf(
            "点右上角「设置」或首页底部「AI 引擎」选服务商，填好接口地址和 API Key，再选一个支持识图的模型。",
            "方式 A（免悬浮窗）：在首页点「导入截图分析」，或直接把微信/相册聊天截图与滚动长截图分享给「屏语」。",
            "方式 B（悬浮球）：授予悬浮窗权限后，通过首页或状态栏快捷开关打开悬浮球；切到微信等聊天界面轻点「屏语」开始采集，平时不用约 2.5 秒后会自动吸附侧边收拢。",
            "采集完点胶囊上的「总结」，可在发送前确认面板调整额外要求并发送；结果页支持一键复制回复与「关球」快速退出。",
        ),
    ),
    HelpSection(
        title = "手动模式（默认推荐）",
        bullets = listOf(
            "无需开启无障碍，自己上下滑动聊天，停顿约 0.4 秒自动抓一屏；新内容不足 40% 屏时不会重复截。",
            "点「+1」立即补抓当前屏。",
            "点「总结」时会自动补抓底部最新的一条消息。",
        ),
    ),
    HelpSection(
        title = "自动长截图（可选）",
        bullets = listOf(
            "需在系统设置手动开启无障碍服务；如果转账时遇到风控提示，建议切回「手动滑动」或改用「长截图分享」并关闭无障碍。",
            "默认从上往下：先把聊天停在要开始的位置，再点悬浮球，会自动往下截到最新消息。",
            "也可以在主页「采屏设置」里点一下「下翻最新 / 上翻历史」切换方向：从当前位置往上翻历史，发送前自动整理为从旧到新。",
            "翻到底/顶或达到屏数上限时自动停止并震动提示，不会自动发起总结，需要你点「总结」。",
            "采集中可以点胶囊上的「自动 / 手动」随时切换，两种方式截的图会合并到同一批。",
        ),
    ),
    HelpSection(
        title = "无障碍：开启与保持",
        bullets = listOf(
            "无障碍（canRetrieveWindowContent=false）只用来模拟滑动，不读取任何界面文字、不落盘，仅在内存中比对前台应用包名以实现切屏或下拉通知栏时立即中止自动长截图，不点击、不发送消息。",
            "开启路径：点下方「去开启」→ 已下载的应用 / 已安装的服务 →「屏语 · 自动长截图」→ 打开。",
            "Android 13 及以上，如果开关是灰色的：点「应用信息」→ 右上角 ⋮ →「允许受限设置」，再回来开启。",
            "部分手机划掉后台或一键清理时会\"强行停止\"屏语，系统会随之自动关闭它的无障碍，这是安卓系统的规定，App 无法阻止。",
            "想保持开启：在最近任务里给屏语加锁（下拉或长按卡片，点小锁），并点「电池优化」把屏语设为「无限制 / 允许后台运行」。进入「分析记录」或展开 API Key 时会启用防截屏保护（最近任务缩略图可能显示空白）。",
        ),
        showAccessibilityActions = true,
    ),
    HelpSection(
        title = "为什么每次都弹「开始录制屏幕」",
        bullets = listOf(
            "这是安卓系统对截屏的强制确认（Android 14 起每次采集都要确认），App 无法跳过。",
        ),
    ),
    HelpSection(
        title = "识图清晰度与采屏",
        bullets = listOf(
            "采集完成后直接把去重后的聊天截图发给多模态视觉大模型分析，能同时看懂文字、左右气泡归属、头像昵称与表情包/配图。",
            "可在主页「采屏设置」切换「标准省流」（默认，更快更省 Token）或「高清精读」（适合极小字号、长图表格或图片细节）。",
            "每屏是一张去重后的截图，不必截满上限，随时可点「总结」。",
            "发前确认页支持缩略图预览与单帧删除；「采屏设置」默认开启「隐私裁剪」，自动遮蔽顶部状态栏（通知/验证码）与底部输入草稿区，减少敏感信息误发。",
        ),
    ),
    HelpSection(
        title = "三维度自由组合",
        bullets = listOf(
            "「对方关系」「沟通目的」「表达语气」彼此独立：选关系不会强制改写语气，比如熟人朋友既可以互怼吐槽，也可以温和委婉或幽默安慰。",
            "默认开启「机智幽默」语气，可自由多选任意种语气（无数量上限），未勾选时由 AI 结合关系与目的自动挑 2 种。",
            "在语气设置里可选择每种语气生成 3~5 条候选（默认 4 条），结果面板按语气分组，点任意一条即可一键复制。",
            "「我的身份与偏好」写的内容会作为长期补充说明，帮助回复更贴合你的说话习惯。",
        ),
    ),
    HelpSection(
        title = "分析记录留档与隐私",
        bullets = listOf(
            "无本机 OCR：采集去重后的聊天截图直传你在设置中配置的多模态视觉大模型。",
            "默认开启自动留档（最多 50 条）：每次分析后把实际发给 AI 的截图、指令与 AI 返回保存在应用私有目录（filesDir/analysis_archive/），采用独立 Android Keystore AES-256-GCM + AAD 静态加密（加密失败直接回滚、绝不降级明文，无缝兼容读取旧版明文留档）；已禁用云备份与换机迁移。",
            "可在首页「分析记录」查看每张发出截图大图、复制原文，并支持单条删除、批量删除、清空全部或关闭自动留档。分析记录页与展开 Key 时自动防截屏，复制报错/总结/指令/原文时在 Android 13+ 隐藏剪贴板浮窗预览。",
            "API Key 使用另一枚独立 Android Keystore AES-256-GCM 密钥加密保存（带 AAD 绑定，与留档密钥物理隔离，失败绝不降级明文），只发给你配置的模型服务。",
            "不注入第三方 App；无障碍坚持 canRetrieveWindowContent=false，仅模拟滑动并在内存比对前台包名以支持切屏/下拉通知栏即中止，不读取文字、不自动点击或发送消息。悬浮服务收起态满 15 分钟自动清空内存画面，并采用 START_NOT_STICKY。",
        ),
    ),
    HelpSection(
        title = "应用更新",
        bullets = listOf(
            "在右上角「设置」里的「应用版本」可检查更新，发现新版本时主页顶部也会自动提示；应用内仅接受官方 GitHub Releases HTTPS 链接，强制校验 SHA-256、包名、防降级与签名一致性后覆盖安装，已保存的 Key 和配置不会丢失。",
        ),
    ),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HelpGuideSheetContent(
    accessibilityEnabled: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "使用说明",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = colors.onSurface,
        )

        for (section in HELP_SECTIONS) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = section.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (bullet in section.bullets) {
                        Text(
                            text = "• $bullet",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (section.showAccessibilityActions) {
                    val accent = if (accessibilityEnabled) Color(0xFF18A974) else Color(0xFFD97706)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "当前无障碍状态",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        Surface(
                            color = accent.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(6.dp),
                        ) {
                            Text(
                                text = if (accessibilityEnabled) "已开启" else "未开启",
                                style = MaterialTheme.typography.labelSmall,
                                color = accent,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedButton(
                            onClick = onOpenAccessibilitySettings,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = if (accessibilityEnabled) "无障碍设置" else "去开启",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenAppDetails,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = "应用信息",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenBatterySettings,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = "电池优化",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}
