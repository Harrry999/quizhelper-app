package com.quizhelper.app

/**
 * Toàn bộ địa chỉ máy chủ và các hằng số cấu hình của app nằm ở đây.
 * Muốn đổi địa chỉ web, chỉ cần sửa dòng BASE_URL.
 */
object AppConfig {
    const val BASE_URL = "https://quizhelper-nine.vercel.app"

    const val API_INIT_URL = "$BASE_URL/api/init"
    const val API_REDEEM_URL = "$BASE_URL/api/redeem"
    const val API_SOLVE_URL = "$BASE_URL/api/solve"
    const val GET_CREDIT_URL_PREFIX = "$BASE_URL/get-credit?uid="

    const val DEEP_LINK_SCHEME = "quizapp"
    const val DEEP_LINK_HOST = "redeem"

    const val CODE_LENGTH = 8

    const val MAX_IMAGE_WIDTH = 1080
    const val JPEG_QUALITY = 75
    const val BLACK_BRIGHTNESS_LIMIT = 12

    const val CONNECT_TIMEOUT_SECONDS = 15L
    const val WRITE_TIMEOUT_SECONDS = 60L
    const val READ_TIMEOUT_SECONDS = 75L
}
