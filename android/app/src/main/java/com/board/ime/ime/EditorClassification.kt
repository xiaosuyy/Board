package com.board.ime.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo

/**
 * 编辑器类别判定的**唯一口径**：控制器（层 / 隐私门）与服务
 * （翻译自动外发门 / 语音门 / 表情记最近）共用同一份，
 * 不再各写一套导致 OTP-by-hint 在控制器是敏感框、在服务却能自动翻译。
 */
internal object EditorClassification {

    /** View.AUTOFILL_HINT_SMS_OTP 的值（API 26+，字面量避免版本门） */
    private const val OTP_AUTOFILL_HINT = "smsOTPCode"

    /** hint / label 里明说验证码的中文词（子串匹配） */
    private val OTP_HINT_WORDS_CN = listOf("验证码", "校验码", "短信码", "动态码")

    /**
     * 英文验证码词必须**词边界**匹配：`otp` 子串会把 hotpot（火锅店搜索框）
     * 误判成验证码框（数字盘 + 敏感门全开）。`otp123` / `OTP code` 仍命中，
     * `myotp` / `hotpot` 不命中。
     */
    private val OTP_HINT_REGEX = Regex(
        "(?<![a-z])(otp|verification code|verify code|sms code)(?![a-z])",
    )

    /** 邮箱框：强制英文直输 + 域名补全（与网址框分开判定） */
    fun isEmail(info: EditorInfo?): Boolean =
        info != null && isEmailInputType(info.inputType)

    fun isEmailInputType(inputType: Int): Boolean {
        if ((inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        return when (inputType and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            -> true

            else -> false
        }
    }

    /**
     * 网址框（浏览器地址栏等）：**不强制英文**——地址栏兼作搜索框，
     * 必须能切中文打搜索词；切英文时逐字直输打域名。隐私门（不学习 /
     * 不注入候选 / 翻译不自动外发）仍与邮箱框同级，见 [isEmailOrUrl]。
     */
    fun isUrl(info: EditorInfo?): Boolean =
        info != null && isUrlInputType(info.inputType)

    fun isUrlInputType(inputType: Int): Boolean =
        (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            (inputType and InputType.TYPE_MASK_VARIATION) ==
            InputType.TYPE_TEXT_VARIATION_URI

    /** 邮箱 / 网址框的共同隐私口径（不含语言强制，语言只认邮箱） */
    fun isEmailOrUrl(info: EditorInfo?): Boolean =
        info != null && isEmailOrUrlInputType(info.inputType)

    fun isEmailOrUrlInputType(inputType: Int): Boolean =
        isEmailInputType(inputType) || isUrlInputType(inputType)

    /** 密码 / 验证码类输入框（按 EditorInfo.inputType 判定，含数字密码） */
    fun isPassword(info: EditorInfo?): Boolean {
        if (info == null) return false
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        return when (info.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /** 数字密码型输入框：隐私按密码框，布局给数字盘 */
    fun isNumericPassword(info: EditorInfo?): Boolean =
        info != null &&
            (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_NUMBER &&
            (info.inputType and InputType.TYPE_MASK_VARIATION) ==
            InputType.TYPE_NUMBER_VARIATION_PASSWORD

    /**
     * 验证码输入框兜底识别：很多宿主把验证码框声明成普通 text / 文本密码，
     * 只看 inputType 会给字母层。autofillHints 含 SMS OTP、或 hint / label
     * 明说验证码时按验证码处理（数字盘 + 敏感门）。邮箱 / 网址框不误判。
     */
    fun isOtp(info: EditorInfo?): Boolean {
        if (info == null || isEmailOrUrl(info)) return false
        // EditorInfo 无公开 autofillHints 字段：宿主可能经 extras / privateImeOptions
        // 透传，个别 ROM 字段反射兜底，拿不到就靠 hint / label
        val hintSources = listOfNotNull(
            runCatching {
                info.javaClass.getField("autofillHints").get(info) as? Array<*>
            }.getOrNull()?.joinToString(" "),
            runCatching { info.extras?.getString("autofillHints") }.getOrNull(),
            info.privateImeOptions,
        )
        if (hintSources.any { OTP_AUTOFILL_HINT in it }) return true
        val text = listOfNotNull(info.hintText, info.label)
            .joinToString(" ").lowercase()
        return OTP_HINT_WORDS_CN.any { it in text } || OTP_HINT_REGEX.containsMatchIn(text)
    }

    /**
     * 数字 / 电话 / 日期时间类输入框（密码型数字框除外，由密码分支先处理）。
     * DATETIME（日期 / 时间）同数字框：九宫格数字盘 + 逐字直上 + 自动空格禁用，
     * 否则时间框只能在字母层切 123、数字还攒组词，宿主格式化不触发。
     */
    fun isNumberLike(info: EditorInfo?): Boolean =
        info != null && when (info.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_DATETIME -> true
            else -> false
        }

    /** 输入框明确声明不要联想（NO_SUGGESTIONS） */
    fun declaresNoSuggestions(info: EditorInfo?): Boolean =
        info != null && info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0

    fun noPersonalizedLearning(info: EditorInfo?): Boolean =
        info != null &&
            info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0

    /**
     * 敏感框：密码 / NO_SUGGESTIONS / 禁止个性化学习。
     * 翻译永不读取或外发其中文本，语音禁用，注入候选 / 学习全关。
     */
    fun isSensitive(info: EditorInfo?): Boolean =
        info != null && (isPassword(info) || declaresNoSuggestions(info) ||
            noPersonalizedLearning(info))

    /**
     * 翻译**自动**外发禁止（面板打开自动翻 / 译模式 / 切语言自动重翻）：
     * OTP-by-hint 与邮箱 / 网址框打开面板只显示原文，用户点「翻译」才外发；
     * 敏感框更进一步，面板根本不打开（见 [isSensitive]）。
     */
    fun translationAutoSendBlocked(info: EditorInfo?): Boolean =
        isOtp(info) || isEmailOrUrl(info)

    /** 语音入口门：密码 / 验证码框禁用（说密码等于外放 + 识别文本落面板） */
    fun voiceBlocked(info: EditorInfo?): Boolean = isPassword(info) || isOtp(info)

    /**
     * 数字 / 电话 / 日期时间框的语音结果过滤：只保留该类框能接受的字符
     * （数字与 + * # . , : / - 空格），非数字语音不直上污染号码 / 日期。
     * 中文数字读法（一二三）不做转换，过滤后为空由调用方提示。
     */
    fun filterVoiceTextForNumberEditor(text: String): String =
        text.filter { it.isDigit() || it in "+*#.,:/- " }.trim()
}
