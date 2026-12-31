package io.nyangmeong.smartroutine.recipe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.runner.RunStorage
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 화면 표본: 화면 모델의 화면마다, 확실히 그 화면이었던 순간의 트리와 작은 사진.
 * 파일: files/screens/<앱 패키지>/<화면 이름>/<시각>.json (+ 같은 이름 .jpg). 화면 이름의 '/'는 "__".
 * 쓰는 곳: 특징을 다시 배울 때 기준, 그림으로 화면 틀 영역 비교, 애매할 때 AI에게 보여 줄 예.
 * 트리는 화면 모델과 같은 규칙으로 적는다: 누를 수 있는 요소·제목·선택된 탭 글자는 그대로, 그 밖의 글자는 해시.
 * 성공한 실행에서만 쓰고, 화면마다 [MAX]개(새 것 남김). 화면 모델에서 화면이 지워지면 표본도 지운다
 */
object ScreenSamples {
    private const val TAG = "Samples"
    const val MAX = 5

    /** 이보다 오래된 표본만 있으면 새로 찍는다 (앱 화면이 바뀌어도 표본이 따라가게) */
    private const val REFRESH_DAYS = 30

    /** 사진 가로 픽셀 (화면 틀 비교와 AI 보기에 충분하고 글자는 거의 안 읽히는 크기) */
    const val PHOTO_WIDTH = 270

    /** 표본 트리의 요소 하나. [feature]: `t:글자` 또는 `h:해시`, 글자 없으면 빈 값 */
    data class Node(
        val cls: String, val id: String, val feature: String, val clickable: Boolean, val inList: Boolean,
        val l: Int, val t: Int, val r: Int, val b: Int,
    )

    fun dirName(key: String) = key.replace("/", "__")

    /** 지금 화면 → 표본 트리 */
    fun nodes(snap: ScreenSnapshot, salt: String = SigFeatures.SALT): List<Node> {
        val p = ScreenPrint.of(snap)
        val named = (listOfNotNull(p.heading) + p.selected).toSet()
        val inList = snap.inCollection()
        return snap.meaningful().map { e ->
            val label = e.text.ifBlank { e.desc }.trim()
            val feature = when {
                label.isEmpty() -> ""
                e.clickable || label in named -> "t:$label"
                else -> "h:" + SigFeatures.hash(salt, label)
            }
            Node(e.className.substringAfterLast('.'), e.resourceId.substringAfter(":id/"), feature, e.clickable, e.index in inList,
                e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom)
        }
    }

    fun toJson(nodes: List<Node>, at: String, width: Int, height: Int, photo: String?, activity: String?, popup: Boolean): JSONObject =
        JSONObject().apply {
            put("at", at)
            put("screen", JSONArray(listOf(width, height)))
            activity?.let { put("activity", it) }
            if (popup) put("popup", true)
            photo?.let { put("photo", it) }
            put("nodes", JSONArray().apply {
                for (n in nodes) put(JSONArray(listOf(n.cls, n.id, n.feature, (if (n.clickable) "C" else "") + (if (n.inList) "L" else ""), n.l, n.t, n.r, n.b)))
            })
        }

    fun parseNodes(o: JSONObject): List<Node> {
        val a = o.optJSONArray("nodes") ?: return emptyList()
        return (0 until a.length()).map { i ->
            val x = a.getJSONArray(i)
            val f = x.getString(3)
            Node(x.getString(0), x.getString(1), x.getString(2), 'C' in f, 'L' in f, x.getInt(4), x.getInt(5), x.getInt(6), x.getInt(7))
        }
    }

    private fun appDir(context: Context, pkg: String): File? = ScreenStore.dir(context)?.let { File(it, pkg) }

    private fun screenDir(context: Context, pkg: String, key: String): File? = appDir(context, pkg)?.let { File(it, dirName(key)) }

    private fun samples(d: File?): List<File> = d?.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }

    /** 이 화면에 표본을 더 찍을지: [MAX]개보다 적거나 가장 새 것이 [REFRESH_DAYS]일 넘음 */
    fun wanted(context: Context, pkg: String, key: String): Boolean {
        val list = samples(screenDir(context, pkg, key))
        if (list.size < MAX) return true
        return list.last().lastModified() < System.currentTimeMillis() - REFRESH_DAYS * 24L * 3600 * 1000
    }

    /**
     * 실행에서 [m] 레시피의 상태 경로 → 화면 모델의 화면 이름 (users로 찾음). 모델에 없는 상태는 빠짐.
     * 내장 레시피는 파일이 안 바뀌어 상태 이름이 모델 이름과 다를 수 있다(이름이 겹쳐 "완료 2"가 됨):
     * 쓰지 않는 반영 계산([ScreenModel.store])의 바뀐 이름으로 맞춘다
     */
    fun keys(context: Context, m: Machine): Map<String, String> {
        val models = HashMap<String, AppScreens?>()
        fun model(app: String) = models.getOrPut(app) { ScreenStore.load(context, app) }
        val renamed = runCatching { ScreenModel.store(m, { model(it) }, ScreenModel.Mode.SEED, null).renamed }
            .onFailure { SrLog.w(TAG, "표본 이름 맞추기 실패: ${m.id}", it) }.getOrDefault(emptyMap())
        val out = HashMap<String, String>()
        for (s in m.allStates) {
            val a = ScreenModel.appOf(m, s)?.let(::model) ?: continue
            val users = setOf("${m.id}:${s.path}", "${m.id}:${renamed[s.path] ?: s.path}")
            a.screens.entries.firstOrNull { e -> e.value.users.any { it in users } }?.let { out[s.path] = it.key }
        }
        return out
    }

    /** 표본 하나 쓰기. [photo]는 [PHOTO_WIDTH]로 줄여 JPEG. 쓴 파일 이름. 쓰지 못하면 예외 */
    fun write(context: Context, pkg: String, key: String, activity: String?, popup: Boolean, nodes: List<Node>, photo: Bitmap?, width: Int, height: Int): String {
        val d = screenDir(context, pkg, key) ?: throw IOException("외부 저장소를 쓸 수 없음")
        if (!d.isDirectory && !d.mkdirs()) throw IOException("폴더를 만들 수 없음: $d")
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val jpg = photo?.let { b ->
            val name = "$ts.jpg"
            RunStorage.writeJpeg(b, File(d, name), PHOTO_WIDTH.toFloat() / b.width)
            name
        }
        File(d, "$ts.json").writeText(toJson(nodes, ts, width, height, jpg, activity, popup).toString() + "\n")
        val list = samples(d)
        for (old in list.dropLast(MAX)) {
            old.delete()
            File(d, old.name.removeSuffix(".json") + ".jpg").delete()
        }
        return "$pkg/${d.name}/$ts"
    }

    /** 사진 → 밝기 ([PHOTO_WIDTH] 가로로 줄여서) */
    fun lum(src: Bitmap): FrameMatch.Lum {
        val w = PHOTO_WIDTH
        val h = (src.height * w.toFloat() / src.width).toInt().coerceAtLeast(1)
        val b = if (src.width == w && src.height == h) src else Bitmap.createScaledBitmap(src, w, h, true)
        val sw = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        val px = IntArray(w * h)
        sw.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            px[i] = (((c shr 16) and 0xff) * 299 + ((c shr 8) and 0xff) * 587 + (c and 0xff) * 114) / 1000
        }
        return FrameMatch.Lum(w, h, px)
    }

    /** 화면의 사진 있는 표본들 (그림 비교용). 읽지 못한 표본은 건너뜀(로그) */
    fun forMatch(context: Context, pkg: String, key: String): List<FrameMatch.Sample> {
        val d = screenDir(context, pkg, key) ?: return emptyList()
        return samples(d).mapNotNull { f ->
            try {
                val o = JSONObject(f.readText())
                val photo = o.optString("photo").ifBlank { null } ?: return@mapNotNull null
                val bmp = BitmapFactory.decodeFile(File(d, photo).absolutePath) ?: return@mapNotNull null
                val size = o.getJSONArray("screen")
                FrameMatch.Sample(FrameMatch.grid(lum(bmp)), parseNodes(o), size.getInt(0), size.getInt(1))
            } catch (e: Exception) {
                SrLog.w(TAG, "표본을 읽지 못함: ${f.absolutePath}", e)
                null
            }
        }
    }

    /** 가장 새 표본 사진 (AI 판정에 보여 줌). 없으면 null */
    fun latestPhoto(context: Context, pkg: String, key: String): Bitmap? {
        val d = screenDir(context, pkg, key) ?: return null
        val f = d.listFiles { x -> x.isFile && x.name.endsWith(".jpg") }.orEmpty().maxByOrNull { it.name } ?: return null
        return BitmapFactory.decodeFile(f.absolutePath)
    }

    /** 화면 이름이 바뀌면 표본 폴더도 (자식 화면 포함) */
    fun rename(context: Context, pkg: String, from: String, to: String) {
        val a = appDir(context, pkg)?.takeIf { it.isDirectory } ?: return
        val f = dirName(from)
        for (d in a.listFiles { x -> x.isDirectory }.orEmpty()) {
            val n = d.name
            val next = if (n == f) dirName(to) else if (n.startsWith(f + "__")) dirName(to) + n.removePrefix(f) else continue
            if (!d.renameTo(File(a, next))) SrLog.w(TAG, "표본 폴더 이름을 못 바꿈: $pkg/$n → $next")
        }
    }

    /** 화면 모델에 없는 화면의 표본을 지운다 ([keysOf]: 앱 → 화면 이름들, 모델 파일이 없으면 null). 지운 폴더 수 */
    fun prune(context: Context, keysOf: (String) -> Set<String>?): Int {
        val root = ScreenStore.dir(context)?.takeIf { it.isDirectory } ?: return 0
        var gone = 0
        for (a in root.listFiles { f -> f.isDirectory && f.name != "backup" }.orEmpty()) {
            val keep = keysOf(a.name)?.map(::dirName)?.toSet() ?: emptySet()
            for (d in a.listFiles { f -> f.isDirectory && f.name !in keep }.orEmpty()) {
                if (d.deleteRecursively()) gone++ else throw IOException("표본 폴더를 지우지 못함: ${d.absolutePath}")
            }
            if (a.listFiles().isNullOrEmpty()) a.delete()
        }
        if (gone > 0) SrLog.i(TAG, "화면 모델에 없는 화면의 표본 ${gone}개 폴더 지움")
        return gone
    }
}
