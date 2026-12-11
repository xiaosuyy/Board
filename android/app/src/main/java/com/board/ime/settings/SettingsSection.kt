package com.board.ime.settings

import androidx.annotation.DrawableRes
import com.board.ime.R

/**
 * 设置的一级分类。
 *
 * 首页**只列这些入口**（外加最上方的状态区、最下方的版本号），
 * 一级页面不堆解释文字，详细、低频的设置都放进各自的二级页面。
 *
 * [icon] 用于首页列表左侧的图标底（对齐 iOS 设置那种一眼扫完的列表）。
 */
enum class SettingsSection(
    val title: String,
    val summary: String,
    @param:DrawableRes val icon: Int,
    /** 首页图标块 135deg 双色渐变（照 GitHub 项目库空间分类色） */
    val tintStart: Int,
    val tintEnd: Int,
) {
    INPUT("输入", "联想词、双拼与模糊音", R.drawable.ic_board_edit, 0xFF007AFF.toInt(), 0xFF5AC8FA.toInt()),
    KEYBOARD("键盘", "按键反馈与输入习惯", R.drawable.ic_board_keyboard_hide, 0xFF5856D6.toInt(), 0xFFAF52DE.toInt()),
    APPEARANCE("外观", "主题、尺寸、颜色与圆角", R.drawable.ic_board_theme, 0xFFFF2D55.toInt(), 0xFFFF6482.toInt()),
    DICTIONARY("词库", "我的词库、学习词、导入导出", R.drawable.ic_board_phrases, 0xFFFF9500.toInt(), 0xFFFFCC00.toInt()),
    CLIPBOARD("剪贴板", "历史、敏感内容、清理", R.drawable.ic_board_clipboard, 0xFF30D1B8.toInt(), 0xFF34C759.toInt()),
    LIBRARY("云端资料库", "跨设备的图片与文件", R.drawable.ic_board_cloud, 0xFF32ADE6.toInt(), 0xFF64D2FF.toInt()),
    ACCOUNT("账号与同步", "WebDAV 登录、头像与同步", R.drawable.ic_board_avatar, 0xFFBF5AF2.toInt(), 0xFFDA8FFF.toInt()),
    TRANSLATION("翻译", "翻译服务", R.drawable.ic_board_translate, 0xFF0A84FF.toInt(), 0xFF64D2FF.toInt()),
    VOICE("语音", "离线语音识别", R.drawable.ic_board_voice, 0xFFFF375F.toInt(), 0xFFFF9F0A.toInt()),
    ADVANCED("高级", "存储空间与输入法状态", R.drawable.ic_board_settings, 0xFF636366.toInt(), 0xFFAEAEB2.toInt()),
    ABOUT("关于", "项目介绍、版本与更新", R.drawable.ic_board_info, 0xFF8E8E93.toInt(), 0xFFC7C7CC.toInt()),
    ;

    companion object {
        fun fromName(value: String?): SettingsSection =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: INPUT
    }
}
