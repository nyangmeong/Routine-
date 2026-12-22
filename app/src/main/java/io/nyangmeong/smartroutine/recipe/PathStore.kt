package io.nyangmeong.smartroutine.recipe

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 마지막 성공한 실행에서 단계마다 본 "누르기 직전 화면" (files/paths/<id>.json).
 * 녹화 때 적은 화면보다 정확하다: 실행기는 화면을 읽고 나서 누르므로 누르는 순간과 겹치지 않는다.
 * 경로 줄이기(편집 화면)에서 쓴다. 구조 정보만 넣는다(ScreenHint).
 */
object PathStore {
    private const val TAG = "PathStore"

    /** 단계 구성이 바뀌었는지 알아보는 표시. AI 개선은 글자를 뒤에 붙이므로 첫 글자만 본다 */
    fun signature(steps: List<Step>): List<String> = steps.map { s ->
        s.javaClass.simpleName + ":" + when (s) {
            is Step.Tap -> s.target.textAny.firstOrNull() ?: s.target.textContains.firstOrNull() ?: s.target.resourceId ?: s.target.className
            is Step.Launch -> s.packageName
            else -> ""
        }
    }

    private fun file(context: Context, id: String): File? =
        context.getExternalFilesDir(null)?.let { File(File(it, "paths"), "$id.json") }

    fun delete(context: Context, id: String) {
        file(context, id)?.delete()
    }

    fun save(context: Context, id: String, steps: List<Step>, screens: List<ScreenHint?>) {
        val f = file(context, id) ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(JSONObject().apply {
                put("signature", JSONArray(signature(steps)))
                put("screens", JSONArray().apply { screens.forEach { put(it?.toJson() ?: JSONObject.NULL) } })
            }.toString(2))
        }.onFailure { SrLog.e(TAG, "저장 실패: $f", it) }
    }

    /** 저장된 화면 목록. 없거나 단계 구성이 달라졌으면 null */
    fun load(context: Context, id: String, steps: List<Step>): List<ScreenHint?>? {
        val f = file(context, id)?.takeIf { it.exists() } ?: return null
        return runCatching {
            val o = JSONObject(f.readText())
            val sig = o.getJSONArray("signature").let { a -> (0 until a.length()).map { a.getString(it) } }
            if (sig != signature(steps)) {
                SrLog.d(TAG, "$id: 단계가 바뀌어 저장된 화면을 안 씀")
                return null
            }
            val a = o.getJSONArray("screens")
            (0 until a.length()).map { i -> a.optJSONObject(i)?.let(ScreenHint::fromJson) }
        }.onFailure { SrLog.e(TAG, "읽기 실패: $f", it) }.getOrNull()
    }
}
