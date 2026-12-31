import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.lang.reflect.Constructor
import java.lang.reflect.GenericArrayType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.net.URLClassLoader
import java.util.zip.ZipFile

/**
 * native-image arguments that leave out the SDKs' own reflection configs, which [SdkReflectConfig] replaces. Each
 * option takes a pattern for the jar and one for the file in it.
 */
val excludeSdkReflectConfigs = listOf(
    "--exclude-config", "anthropic-java-core.*[.]jar", "anthropic-java-core/reflect-config[.]json",
    "--exclude-config", "openai-java-core.*[.]jar", "native-image/reflect-config[.]json",
    "--exclude-config", "google-genai.*[.]jar", "reflect-config[.]json",
)

private const val JACKSON_ANNOTATIONS = "com.fasterxml.jackson.annotation."

/**
 * Writes the part of the model SDKs' native-image reflection configs that piji uses.
 *
 * The SDKs register every type of every API they cover, more than 25,000, and native-image compiles all of them into the
 * binary. This keeps the types reachable from [roots], the request and response types piji uses, together with the
 * SDKs' shared classes. The SDKs' own configs must then be left out with `--exclude-config`.
 */
@CacheableTask
abstract class SdkReflectConfig : DefaultTask() {
    /** The jars to read the types and the SDKs' own configs from. */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** Binary names of the SDK types that piji serializes or deserializes. */
    @get:Input
    abstract val roots: ListProperty<String>

    /** Prefixes of the SDKs' packages: the search for types stays inside them. */
    @get:Input
    abstract val sdkPackages: ListProperty<String>

    /** Prefixes of the entries to keep whether or not a root reaches them. */
    @get:Input
    abstract val keep: ListProperty<String>

    /** Methods that an SDK looks up by name, by the binary name of their class. */
    @get:Input
    abstract val namedMethods: MapProperty<String, List<String>>

    /** Path of the config inside [outputDirectory]. */
    @get:Input
    abstract val configPath: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val urls = classpath.files.map { it.toURI().toURL() }.toTypedArray()
        val entries = sdkEntries()
        val missing = roots.get() - entries.map { it["name"] as String }.toSet()
        if (missing.isNotEmpty()) {
            throw GradleException("The SDKs' reflection configs have no entry for $missing")
        }
        val kept = URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->
            val reachable = reachableTypes(loader).associateBy { it.name }
            entries.mapNotNull { entry ->
                val name = entry["name"] as String
                val type = reachable[name]
                when {
                    type != null -> withJacksonMembers(entry, type)
                    keep.get().any(name::startsWith) -> entry
                    else -> null
                }
            } + namedMethods.get().map { (name, methods) -> namedMethodsEntry(loader, name, methods) }
        }
        val file = outputDirectory.file(configPath).get().asFile
        file.parentFile.mkdirs()
        file.writeText(JsonOutput.toJson(kept))
        logger.info("Kept ${kept.size} of the SDKs' ${entries.size} reflection entries")
    }

    /**
     * Adds the methods and constructors that Jackson calls because of their annotations. The OpenAI SDK's config was
     * recorded from its tests and lacks some, such as the setter for fields that the SDK does not know.
     */
    private fun withJacksonMembers(entry: Map<*, *>, type: Class<*>): Map<*, *> {
        val listed = (entry["methods"] as List<*>?).orEmpty()
        val annotated = (type.declaredMethods.toList() + type.declaredConstructors)
            .filter { member -> member.annotations.any { it.annotationClass.java.name.startsWith(JACKSON_ANNOTATIONS) } }
            .map { member ->
                mapOf(
                    "name" to if (member is Constructor<*>) "<init>" else member.name,
                    "parameterTypes" to member.parameterTypes.map { it.typeName },
                )
            }
        return entry + ("methods" to (listed + annotated).distinct())
    }

    private fun namedMethodsEntry(loader: ClassLoader, name: String, methods: List<String>): Map<String, Any> {
        val declared = Class.forName(name, false, loader).declaredMethods
        return mapOf(
            "name" to name,
            "methods" to methods.flatMap { method ->
                declared.filter { it.name == method }
                    .ifEmpty { throw GradleException("$name has no method $method") }
                    .map { mapOf("name" to method, "parameterTypes" to it.parameterTypes.map { type -> type.typeName }) }
            },
        )
    }

    /** Follows fields, constructor parameters, nested types and superclasses from the roots. */
    private fun reachableTypes(loader: ClassLoader): Set<Class<*>> {
        val seen = linkedSetOf<Class<*>>()
        val todo = ArrayDeque<Class<*>>()
        fun add(type: Type?) {
            when (type) {
                is Class<*> -> {
                    val element = generateSequence<Class<*>>(type) { it.componentType }.last()
                    if (sdkPackages.get().any(element.name::startsWith) && seen.add(element)) {
                        todo.add(element)
                    }
                }
                is ParameterizedType -> {
                    add(type.rawType)
                    type.actualTypeArguments.forEach(::add)
                }
                is WildcardType -> (type.upperBounds + type.lowerBounds).forEach(::add)
                is GenericArrayType -> add(type.genericComponentType)
            }
        }
        roots.get().forEach { add(Class.forName(it, false, loader)) }
        while (todo.isNotEmpty()) {
            val type = todo.removeFirst()
            type.declaredFields.forEach { add(it.genericType) }
            type.declaredConstructors.forEach { constructor -> constructor.genericParameterTypes.forEach(::add) }
            add(type.superclass)
            val generated = autoValueClass(type)
            if (generated != null) {
                // The generated class has the fields, and Jackson creates it through the builders.
                (type.declaredClasses + generated + generated.declaredClasses).forEach(::add)
            } else {
                // Jackson uses neither builders nor visitors.
                type.declaredClasses.filter { it.simpleName !in setOf("Builder", "Visitor") }.forEach(::add)
            }
        }
        // Kotlin's reflection finds a nested class through the classes around it, so those are needed as well.
        return seen.flatMapTo(mutableSetOf()) { type -> generateSequence(type) { it.declaringClass } }
    }

    /** The implementation that AutoValue generated for an abstract type of the Google SDK, if there is one. */
    private fun autoValueClass(type: Class<*>): Class<*>? = try {
        Class.forName("${type.packageName}.AutoValue_${type.simpleName}", false, type.classLoader)
    } catch (_: ClassNotFoundException) {
        null
    }

    private fun sdkEntries(): List<Map<*, *>> = classpath.files.filter { it.name.endsWith(".jar") }.flatMap { jar ->
        ZipFile(jar).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.startsWith("META-INF/native-image/") && it.name.endsWith("/reflect-config.json") }
                .flatMap { JsonSlurper().parse(zip.getInputStream(it)) as List<*> }
                .map { it as Map<*, *> }
                .toList()
        }
    }
}
