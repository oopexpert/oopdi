package de.oopexpert.oopdi;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.oopexpert.oopdi.exception.ClasspathScanFailed;

/**
 * Finds classes on the classpath. Three measures keep the scan cheap:
 *
 * <ul>
 *   <li><b>Scope</b> ({@link #SCOPE_PROPERTY} or the constructor argument): only classpath entries
 *       that contain one of the configured packages are opened and scanned.</li>
 *   <li><b>Jar index</b>: the {@code .class} names of a jar are read once per file version and
 *       shared JVM-wide.</li>
 *   <li><b>Package cache</b>: the classes found below a package are loaded once per scanner (that
 *       is, per container) and only filtered for each further type that is resolved. A scanner
 *       therefore does not see classpath changes that happen after its first scan of a package.</li>
 * </ul>
 */
public class ClasspathScanner {

	/**
	 * System property with a comma-separated list of package names (for example
	 * {@code de.acme.app,de.acme.shared}) that limits the scan to the classpath entries which
	 * contain at least one of these packages. Absent or blank means: scan every entry (default).
	 */
	public static final String SCOPE_PROPERTY = "oopdi.scan.packages";

	private static final Logger log = LoggerFactory.getLogger(ClasspathScanner.class);

	private static final char PACKAGE_SEPARATOR = '.';
	private static final char PATH_SEPARATOR = '/';
	private static final String SUFFIX_CLASS = ".class";
	private static final String SUFFIX_JAR = ".jar";

	/**
	 * JVM-wide index of the {@code .class} entry names per jar, shared by all scanners and
	 * containers so that a jar is read once instead of once per scan. The key contains the file's
	 * modification time and size, so a changed jar is re-indexed (the stale entry is dropped).
	 */
	private static final Map<JarIndexKey, List<String>> JAR_CLASS_NAMES = new ConcurrentHashMap<>();

	private record JarIndexKey(String path, long lastModified, long length) {
	}

	/** Key of the package cache: the classpath string guards against a changed {@code java.class.path}. */
	private record PackageKey(String classPath, String packageName, ClassLoader loader) {
	}

	/** Scope as path prefixes with a trailing separator, e.g. {@code de/acme/app/}; empty = unrestricted. */
	private final List<String> scopePaths;

	/** All classes found below a package (including subpackages), loaded once per scanner. */
	private final Map<PackageKey, List<Class<?>>> classesByPackage = new ConcurrentHashMap<>();

	/**
	 * Creates a scanner whose scope is taken from {@link #SCOPE_PROPERTY} (unrestricted if the
	 * property is absent or blank).
	 */
	public ClasspathScanner() {
		this(parseScope(System.getProperty(SCOPE_PROPERTY)));
	}

	/**
	 * Creates a scanner that only considers classpath entries (directories or jars) containing at
	 * least one of the given packages. Entries without any of them are neither opened nor
	 * scanned. An empty collection (or only blank names) means unrestricted.
	 */
	public ClasspathScanner(Collection<String> scopePackages) {
		this.scopePaths = scopePackages.stream()
				.map(String::trim)
				.filter(name -> !name.isEmpty())
				.map(name -> name.replace(PACKAGE_SEPARATOR, PATH_SEPARATOR) + PATH_SEPARATOR)
				.distinct()
				.toList();
	}

	private static List<String> parseScope(String value) {
		if (value == null || value.isBlank()) {
			return List.of();
		}
		return List.of(value.split(","));
	}

	/**
	 * Scans the classpath for all subclasses or implementations of the given class
	 * within the given package (including subpackages).
	 */
	public <T> Set<Class<T>> findDerivedClasses(Class<T> parentClass, String packageName) {
		try {
			return collectDerivedClasses(parentClass, packageName);
		} catch (ClassNotFoundException | IOException e) {
			throw new ClasspathScanFailed("Failed to scan classpath for subclasses of '%s' in package '%s'.".formatted(parentClass.getName(), packageName), e);
		}
	}

	private <T> Set<Class<T>> collectDerivedClasses(Class<T> parentClass, String packageName) throws ClassNotFoundException, IOException {
		var derivedClasses = new HashSet<Class<T>>();
		for (var candidate : getClassesBelow(packageName, parentClass.getClassLoader())) {
			if (isRelevantSubclass(parentClass, candidate)) {
				@SuppressWarnings("unchecked")
				Class<T> casted = (Class<T>) candidate;
				derivedClasses.add(casted);
			}
		}
		return derivedClasses;
	}

	private List<Class<?>> getClassesBelow(String packageName, ClassLoader loader) throws ClassNotFoundException, IOException {
		var key = new PackageKey(System.getProperty("java.class.path"), packageName, loader);
		var classes = classesByPackage.get(key);
		if (classes == null) {
			classes = List.copyOf(collectClassesBelow(packageName, loader));
			classesByPackage.put(key, classes);
		}
		return classes;
	}

	private Set<Class<?>> collectClassesBelow(String packageName, ClassLoader loader) throws ClassNotFoundException, IOException {
		var classes = new HashSet<Class<?>>();
		for (var classpathEntry : getClassPathEntries()) {
			classes.addAll(getClassesInClasspath(packageName, classpathEntry, loader));
		}
		return classes;
	}

	/**
	 * Scans the classpath (no parent-class/package restriction) for classes carrying the given
	 * annotation. Without a scope this starts from every classpath entry's root; with a scope only
	 * the scoped packages of the relevant entries are visited. Used for background metadata
	 * warmup, which needs to discover all {@code @Injectable} classes up front rather than lazily
	 * per already-known hint type (unlike {@link #findDerivedClasses}).
	 */
	public Set<Class<?>> findAllAnnotatedClasses(Class<? extends Annotation> annotation) {
		try {
			return collectAnnotatedClasses(annotation);
		} catch (IOException e) {
			throw new ClasspathScanFailed("Failed to scan classpath for classes annotated with '%s'.".formatted(annotation.getName()), e);
		}
	}

	private Set<Class<?>> collectAnnotatedClasses(Class<? extends Annotation> annotation) throws IOException {
		var classes = new HashSet<Class<?>>();
		for (var classpathEntry : getClassPathEntries()) {
			classes.addAll(getAnnotatedClassesInClasspath(annotation, classpathEntry));
		}
		return classes;
	}

	private Set<Class<?>> getAnnotatedClassesInClasspath(Class<? extends Annotation> annotation, String classpathEntry) throws IOException {
		if (classpathEntry.endsWith(SUFFIX_JAR)) {
			return getAnnotatedClassesFromJar(annotation, classpathEntry);
		} else {
			return getAnnotatedClassesFromFileSystemEntry(annotation, classpathEntry);
		}
	}

	private Set<Class<?>> getAnnotatedClassesFromFileSystemEntry(Class<? extends Annotation> annotation, String classpathEntry) {
		var root = new File(classpathEntry);
		if (root.isFile() && classpathEntry.endsWith(SUFFIX_CLASS)) {
			var classes = new HashSet<Class<?>>();
			findAnnotatedClassInFile(annotation, "", root).ifPresent(classes::add);
			return classes;
		} else if (root.isDirectory()) {
			return getAnnotatedClassesFromRootDirectory(annotation, root);
		} else {
			return new HashSet<>();
		}
	}

	private Set<Class<?>> getAnnotatedClassesFromRootDirectory(Class<? extends Annotation> annotation, File root) {
		if (scopePaths.isEmpty()) {
			return getAnnotatedClassesFromDirectory(annotation, "", root);
		}
		var classes = new HashSet<Class<?>>();
		for (var scopePath : scopePaths) {
			var scopeDirectory = new File(root, scopePath);
			if (scopeDirectory.isDirectory()) {
				classes.addAll(getAnnotatedClassesFromDirectory(annotation, toPackageName(scopePath), scopeDirectory));
			}
		}
		return classes;
	}

	private Set<Class<?>> getAnnotatedClassesFromJar(Class<? extends Annotation> annotation, String classpathEntry) throws IOException {
		var classes = new HashSet<Class<?>>();
		for (var className : getClassNames(classpathEntry)) {
			if (isInScope(className)) {
				tryLoadIfAnnotated(annotation, toClassName(className)).ifPresent(classes::add);
			}
		}
		return classes;
	}

	private Set<Class<?>> getAnnotatedClassesFromDirectory(Class<? extends Annotation> annotation, String packageName, File directory) {
		var classes = new HashSet<Class<?>>();
		var files = directory.listFiles();
		if (files != null) {
			for (var file : files) {
				classes.addAll(getAnnotatedClassesFromDirectoryEntry(annotation, packageName, file));
			}
		}
		return classes;
	}

	private Set<Class<?>> getAnnotatedClassesFromDirectoryEntry(Class<? extends Annotation> annotation, String packageName, File file) {
		if (file.isDirectory()) {
			return getAnnotatedClassesFromDirectory(annotation, qualifiedName(packageName, file.getName()), file);
		} else {
			var classes = new HashSet<Class<?>>();
			findAnnotatedClassInFile(annotation, packageName, file).ifPresent(classes::add);
			return classes;
		}
	}

	private Optional<Class<?>> findAnnotatedClassInFile(Class<? extends Annotation> annotation, String packageName, File file) {
		if (file.getName().endsWith(SUFFIX_CLASS)) {
			return tryLoadIfAnnotated(annotation, qualifiedName(packageName, simpleClassName(file)));
		} else {
			return Optional.empty();
		}
	}

	private String qualifiedName(String packageName, String simpleName) {
		if (packageName.isEmpty()) {
			return simpleName;
		} else {
			return packageName + PACKAGE_SEPARATOR + simpleName;
		}
	}

	private String simpleClassName(File file) {
		String fileName = file.getName();
		return fileName.substring(0, fileName.length() - SUFFIX_CLASS.length());
	}

	/**
	 * Loads a candidate by name (non-initializing) and checks for the given annotation, treating
	 * any failure to even load the class file as "not a match" rather than aborting the whole
	 * scan. Some class-file entries encountered during a classpath-wide scan are not ordinary
	 * classes at all (for example {@code module-info.class}, which the JVM rejects with a
	 * {@link LinkageError} because it carries the {@code ACC_MODULE} access flag) — a single such
	 * entry must not crash the background warmup job.
	 */
	private Optional<Class<?>> tryLoadIfAnnotated(Class<? extends Annotation> annotation, String className) {
		try {
			return loadIfAnnotated(annotation, className);
		} catch (ClassNotFoundException | LinkageError e) {
			log.debug("Skipping unloadable classpath entry '{}' during annotation scan", className, e);
			return Optional.empty();
		}
	}

	private Optional<Class<?>> loadIfAnnotated(Class<? extends Annotation> annotation, String className) throws ClassNotFoundException {
		var clazz = loadWithoutInitializing(className, getClass().getClassLoader());
		if (clazz.isAnnotationPresent(annotation)) {
			return Optional.of(clazz);
		} else {
			return Optional.empty();
		}
	}

	private Set<Class<?>> getClassesInClasspath(String packageName, String classpathEntry, ClassLoader loader) throws ClassNotFoundException, IOException {
		if (classpathEntry.endsWith(SUFFIX_JAR)) {
			return getClassesFromJar(toPathName(packageName), classpathEntry, loader);
		} else {
			return getClassesFromFileSystemEntry(packageName, classpathEntry, loader);
		}
	}

	private Set<Class<?>> getClassesFromFileSystemEntry(String packageName, String classpathEntry, ClassLoader loader) throws ClassNotFoundException {
		var entry = new File(classpathEntry);
		if (entry.isFile() && classpathEntry.endsWith(SUFFIX_CLASS)) {
			return getClassesFromDirectoryOrClassFile(packageName, entry, loader);
		} else {
			return getClassesFromPackageDirectory(packageName, classpathEntry, loader);
		}
	}

	private Set<Class<?>> getClassesFromPackageDirectory(String packageName, String classpathEntry, ClassLoader loader) throws ClassNotFoundException {
		var directory = new File(classpathEntry, toPathName(packageName));
		if (directory.exists()) {
			return getClassesFromDirectory(packageName, directory, loader);
		} else {
			return new HashSet<>();
		}
	}

	/**
	 * The classpath entries to scan. Without a scope these are all entries of
	 * {@code java.class.path}; with a scope only the directories and jars that contain at least
	 * one scoped package (decided once per call, without scanning their contents).
	 */
	private List<String> getClassPathEntries() throws IOException {
		var entries = System.getProperty("java.class.path").split(File.pathSeparator);
		var relevant = new ArrayList<String>(entries.length);
		for (var entry : entries) {
			if (scopePaths.isEmpty() || containsScope(entry)) {
				relevant.add(entry);
			}
		}
		return relevant;
	}

	private boolean containsScope(String classpathEntry) throws IOException {
		var file = new File(classpathEntry);
		if (file.isDirectory()) {
			return scopePaths.stream().anyMatch(scopePath -> new File(file, scopePath).isDirectory());
		}
		if (classpathEntry.endsWith(SUFFIX_JAR) && file.isFile()) {
			for (var className : getClassNames(classpathEntry)) {
				if (isInScope(className)) {
					return true;
				}
			}
		}
		return false;
	}

	/** Plain loops on purpose: this runs for every class name of every jar. */
	private boolean isInScope(String entryName) {
		if (scopePaths.isEmpty()) {
			return true;
		}
		for (var scopePath : scopePaths) {
			if (entryName.startsWith(scopePath)) {
				return true;
			}
		}
		return false;
	}

	private Set<Class<?>> getClassesFromJar(String path, String classpathEntry, ClassLoader loader) throws ClassNotFoundException, IOException {
		var classes = new HashSet<Class<?>>();
		for (var className : getClassNames(classpathEntry)) {
			if (className.startsWith(path)) {
				classes.add(loadWithoutInitializing(toClassName(className), loader));
			}
		}
		return classes;
	}

	/**
	 * Names of all {@code .class} entries of a jar (with {@code /} separators), read once per jar
	 * file version and shared JVM-wide.
	 */
	private static List<String> getClassNames(String jarPath) throws IOException {
		var file = new File(jarPath);
		var key = new JarIndexKey(file.getAbsolutePath(), file.lastModified(), file.length());
		var indexed = JAR_CLASS_NAMES.get(key);
		if (indexed != null) {
			return indexed;
		}
		var names = readClassNames(jarPath);
		JAR_CLASS_NAMES.keySet().removeIf(other -> other.path().equals(key.path()));
		JAR_CLASS_NAMES.put(key, names);
		return names;
	}

	private static List<String> readClassNames(String jarPath) throws IOException {
		var names = new ArrayList<String>();
		try (var jarFile = new JarFile(jarPath)) {
			var entries = jarFile.entries();
			while (entries.hasMoreElements()) {
				var name = entries.nextElement().getName();
				if (name.endsWith(SUFFIX_CLASS)) {
					names.add(name);
				}
			}
		}
		return List.copyOf(names);
	}

	private static <T> boolean isRelevantSubclass(Class<T> parentClass, Class<?> clazz) {
		return parentClass.isAssignableFrom(clazz) && !parentClass.equals(clazz);
	}

	private Set<Class<?>> getClassesFromDirectory(String packageName, File directory, ClassLoader loader) throws ClassNotFoundException {
		var classes = new HashSet<Class<?>>();
		var files = directory.listFiles();
		if (files != null) {
			for (var file : files) {
				classes.addAll(getClassesFromDirectoryOrClassFile(packageName, file, loader));
			}
		}
		return classes;
	}

	/**
	 * Descends into a subpackage directory of the entry currently being scanned. It deliberately
	 * stays inside this entry: starting a new scan over the whole classpath for every subpackage
	 * would repeat work, because every entry is already visited by the top-level scan.
	 */
	private Set<Class<?>> getClassesFromDirectoryOrClassFile(String packageName, File file, ClassLoader loader) throws ClassNotFoundException {
		var classes = new HashSet<Class<?>>();
		if (file.isDirectory()) {
			classes.addAll(getClassesFromDirectory(qualifiedName(packageName, file.getName()), file, loader));
		} else if (file.getName().endsWith(SUFFIX_CLASS)) {
			classes.add(loadWithoutInitializing(toClassName(packageName, file), loader));
		}
		return classes;
	}

	/**
	 * Loads a class without running its static initializers (initialize = false).
	 */
	private Class<?> loadWithoutInitializing(String className, ClassLoader loader) throws ClassNotFoundException {
		return Class.forName(className, false, loader);
	}

	private String toClassName(String pathName) {
		return pathName.substring(0, pathName.length() - SUFFIX_CLASS.length()).replace(PATH_SEPARATOR, PACKAGE_SEPARATOR);
	}

	private String toClassName(String packageName, File file) {
		return packageName + PACKAGE_SEPARATOR + file.getName().substring(0, file.getName().length() - SUFFIX_CLASS.length());
	}

	private String toPathName(String packageName) {
		return packageName.replace(PACKAGE_SEPARATOR, PATH_SEPARATOR);
	}

	/** Inverse of the scope path form: {@code de/acme/app/} becomes {@code de.acme.app}. */
	private String toPackageName(String scopePath) {
		return scopePath.substring(0, scopePath.length() - 1).replace(PATH_SEPARATOR, PACKAGE_SEPARATOR);
	}
}
