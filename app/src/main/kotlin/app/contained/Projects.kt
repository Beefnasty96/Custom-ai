package app.contained

import android.content.Context
import app.contained.core.PromptBuilder
import app.contained.core.Roleplay
import app.contained.core.WebSource
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Something the user asked the app to read up on. [learnedAt] is 0 until that has happened. */
data class Topic(val name: String, val sources: Set<WebSource>, val learnedAt: Long = 0)

data class Project(val id: String, val name: String, val instructions: String, val topics: List<Topic> = emptyList(), val roleplay: Boolean = false)

/** Each project has its own folder with its own library and chats. Next to them is one library that every project searches. */
class ProjectStore(private val context: Context) {
    private val root = File(context.filesDir, "projects")
    private val listing = File(root, "projects.json")

    @Synchronized fun all(): List<Project> {
        if (!listing.exists()) save(listOf(adoptVersionOne()))
        val array = JSONArray(listing.readText())
        return List(array.length(), array::getJSONObject).map { o ->
            val topics = o.optJSONArray("topics") ?: JSONArray()
            Project(o.getString("id"), o.getString("name"), o.getString("instructions"),
                List(topics.length(), topics::getJSONObject).map { t ->
                    val from = t.getJSONArray("sources")
                    Topic(t.getString("name"), List(from.length(), from::getString).map(WebSource::valueOf).toSet(), t.getLong("learnedAt"))
                }, o.optBoolean("roleplay"))
        }
    }

    @Synchronized fun save(projects: List<Project>) = listing.writeSafely(JSONArray(projects.map { p ->
        JSONObject().put("id", p.id).put("name", p.name).put("instructions", p.instructions).put("roleplay", p.roleplay).put("topics", JSONArray(p.topics.map {
            JSONObject().put("name", it.name).put("sources", JSONArray(it.sources.map(WebSource::name))).put("learnedAt", it.learnedAt)
        }))
    }).toString())

    val shared by lazy { LibraryStore(context, File(context.filesDir, "shared-library")) }
    fun library(p: Project) = LibraryStore(context, File(folder(p), "library"))
    fun chats(p: Project) = ChatStore(File(folder(p), "chats"))
    fun pictures(p: Project) = PictureStore(File(folder(p), "pictures"))
    fun deleteFiles(p: Project) { folder(p).deleteRecursively() }

    fun create(name: String, roleplay: Boolean = false) =
        Project(UUID.randomUUID().toString(), name, if (roleplay) Roleplay.DEFAULT_SCENE else PromptBuilder.DEFAULT_INSTRUCTIONS, roleplay = roleplay)

    private fun folder(p: Project) = File(root, p.id)

    /** Version 0.1 had one library and one set of chats. They become the first project. */
    private fun adoptVersionOne(): Project {
        val saved = context.getSharedPreferences("settings", 0).getString("instructions", null)
        val first = Project("first", "General", saved ?: PromptBuilder.DEFAULT_INSTRUCTIONS)
        folder(first).mkdirs()
        for (name in listOf("library", "chats")) {
            val old = File(context.filesDir, name)
            val new = File(folder(first), name)
            if (old.exists() && !new.exists() && !old.renameTo(new)) error("Couldn't move $name into the first project.")
        }
        return first
    }
}
