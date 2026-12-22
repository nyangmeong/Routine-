package io.nyangmeong.smartroutine

import android.util.Log

/**
 * 앱 전체 공통 로그. 모든 태그 앞에 "SR/"를 붙여서
 *   adb logcat | grep "SR/"
 * 한 줄로 이 앱의 흐름만 볼 수 있게 한다.
 */
object SrLog {
    fun d(tag: String, msg: String) = Log.d("SR/$tag", msg)
    fun i(tag: String, msg: String) = Log.i("SR/$tag", msg)
    fun w(tag: String, msg: String, e: Throwable? = null) = Log.w("SR/$tag", msg, e)
    fun e(tag: String, msg: String, e: Throwable? = null) = Log.e("SR/$tag", msg, e)
}
