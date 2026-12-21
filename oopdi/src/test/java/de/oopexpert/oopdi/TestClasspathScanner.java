package de.oopexpert.oopdi;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import de.oopexpert.oopdi.annotation.Injectable;
import de.oopexpert.teststructure.scope.ScopeMarker;
import de.oopexpert.teststructure.scope.alpha.AlphaBean;
import de.oopexpert.teststructure.scope.beta.BetaBean;
import de.oopexpert.teststructure.scope.gamma.GammaBean;

/**
 * Verifies the classpath scan scope (only entries containing one of the configured packages are
 * scanned), the jar index and that nested packages are not rescanned. The tests replace
 * {@code java.class.path} by artificial entries that only carry class <em>names</em>: the scanner
 * lists entries by name and loads the classes through the regular class loader, so empty files
 * and jar entries are enough.
 */
class TestClasspathScanner {

	private static final String ROOT = "de.oopexpert.teststructure.scope";
	private static final String ALPHA = ROOT + ".alpha";
	private static final String BETA = ROOT + ".beta";
	private static final String GAMMA = ROOT + ".gamma";

	@TempDir
	Path temp;

	@Test
	void scansEveryEntryWithoutScope() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);
		Path jarBeta = jarWith("beta.jar", BetaBean.class);
		Path dirGamma = directoryWith("gamma", GammaBean.class);

		Set<Class<ScopeMarker>> found = scan(new ClasspathScanner(List.of()), dirAlpha, jarBeta, dirGamma);

		Assertions.assertEquals(Set.of(AlphaBean.class, BetaBean.class, GammaBean.class), found);
	}

	@Test
	void scopeSkipsEntriesWithoutScopedPackage() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);
		Path jarBeta = jarWith("beta.jar", BetaBean.class);
		Path dirGamma = directoryWith("gamma", GammaBean.class);

		Set<Class<ScopeMarker>> found = scan(new ClasspathScanner(List.of(ALPHA)), dirAlpha, jarBeta, dirGamma);

		Assertions.assertEquals(Set.of(AlphaBean.class), found);
	}

	@Test
	void scopeAllowsSeveralPackagesAcrossDirectoriesAndJars() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);
		Path jarBeta = jarWith("beta.jar", BetaBean.class);
		Path dirGamma = directoryWith("gamma", GammaBean.class);

		Set<Class<ScopeMarker>> found = scan(new ClasspathScanner(List.of(ALPHA, BETA)), dirAlpha, jarBeta, dirGamma);

		Assertions.assertEquals(Set.of(AlphaBean.class, BetaBean.class), found);
	}

	@Test
	void scopeSelectsEntriesNotClasses() throws IOException {
		// One entry holds alpha and gamma. The scope names alpha only, so the entry is relevant and
		// is scanned completely: the scope decides which entries are opened, not which classes count.
		Path mixed = directoryWith("mixed", AlphaBean.class, GammaBean.class);
		Path dirBeta = directoryWith("beta", BetaBean.class);

		Set<Class<ScopeMarker>> found = scan(new ClasspathScanner(List.of(ALPHA)), mixed, dirBeta);

		Assertions.assertEquals(Set.of(AlphaBean.class, GammaBean.class), found);
	}

	@Test
	void scopeIgnoresMissingEntries() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);

		Set<Class<ScopeMarker>> found = scan(new ClasspathScanner(List.of(ALPHA)), temp.resolve("does-not-exist"),
				temp.resolve("missing.jar"), dirAlpha);

		Assertions.assertEquals(Set.of(AlphaBean.class), found);
	}

	@Test
	void blankScopeNamesMeanUnrestricted() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);
		Path dirGamma = directoryWith("gamma", GammaBean.class);

		Set<Class<ScopeMarker>> found = scan(new ClasspathScanner(List.of(" ", "")), dirAlpha, dirGamma);

		Assertions.assertEquals(Set.of(AlphaBean.class, GammaBean.class), found);
	}

	@Test
	void scopeFromSystemPropertyAcceptsSeveralPackages() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);
		Path jarBeta = jarWith("beta.jar", BetaBean.class);
		Path dirGamma = directoryWith("gamma", GammaBean.class);

		Set<Class<ScopeMarker>> found = withScopeProperty(" " + ALPHA + " , " + GAMMA + " ,, ",
				() -> scan(new ClasspathScanner(), dirAlpha, jarBeta, dirGamma));

		Assertions.assertEquals(Set.of(AlphaBean.class, GammaBean.class), found);
	}

	@Test
	void blankScopePropertyMeansUnrestricted() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);
		Path dirGamma = directoryWith("gamma", GammaBean.class);

		Set<Class<ScopeMarker>> found = withScopeProperty("  ", () -> scan(new ClasspathScanner(), dirAlpha, dirGamma));

		Assertions.assertEquals(Set.of(AlphaBean.class, GammaBean.class), found);
	}

	@Test
	void doesNotRescanTheClasspathForEverySubpackage() throws IOException {
		Path all = directoryWith("all", AlphaBean.class, BetaBean.class, GammaBean.class);
		AtomicInteger scans = new AtomicInteger();
		ClasspathScanner counting = new ClasspathScanner() {
			@Override
			public <T> Set<Class<T>> findDerivedClasses(Class<T> parentClass, String packageName) {
				scans.incrementAndGet();
				return super.findDerivedClasses(parentClass, packageName);
			}
		};

		Set<Class<ScopeMarker>> found = scan(counting, all);

		Assertions.assertEquals(Set.of(AlphaBean.class, BetaBean.class, GammaBean.class), found);
		Assertions.assertEquals(1, scans.get(), "alpha, beta and gamma must be visited by the one top-level scan");
	}

	@Test
	void jarIsReindexedWhenTheFileChanges() throws IOException {
		Path jar = jarWith("changing.jar", BetaBean.class);

		Assertions.assertEquals(Set.of(BetaBean.class), scan(new ClasspathScanner(List.of()), jar));
		Assertions.assertEquals(Set.of(BetaBean.class), scan(new ClasspathScanner(List.of()), jar), "unchanged jar: same result from the index");

		jarWith("changing.jar", AlphaBean.class, GammaBean.class);
		Files.setLastModifiedTime(jar, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));

		Assertions.assertEquals(Set.of(AlphaBean.class, GammaBean.class), scan(new ClasspathScanner(List.of()), jar));
	}

	@Test
	void loadedClassesOfAPackageAreReusedByTheSameScanner() throws IOException {
		Path all = directoryWith("all", AlphaBean.class, BetaBean.class, GammaBean.class);
		ClasspathScanner scanner = new ClasspathScanner(List.of());

		Assertions.assertEquals(Set.of(AlphaBean.class, BetaBean.class, GammaBean.class), scan(scanner, all));

		deleteContents(all);

		Assertions.assertEquals(Set.of(AlphaBean.class, BetaBean.class, GammaBean.class), scan(scanner, all),
				"the second scan of the package must come from the scanner's cache");
		Assertions.assertEquals(Set.of(), scan(new ClasspathScanner(List.of()), all), "a new scanner (new container) scans again");
	}

	@Test
	void packageCacheDoesNotHideAChangedClasspath() throws IOException {
		Path dirAlpha = directoryWith("alpha", AlphaBean.class);
		Path dirBeta = directoryWith("beta", BetaBean.class);
		ClasspathScanner scanner = new ClasspathScanner(List.of());

		Assertions.assertEquals(Set.of(AlphaBean.class), scan(scanner, dirAlpha));
		Assertions.assertEquals(Set.of(BetaBean.class), scan(scanner, dirBeta), "another java.class.path is another cache key");
	}

	@Test
	void annotatedScanWithoutScopeFindsEverythingInDirectory() throws IOException {
		Path all = directoryWith("all", AlphaBean.class, BetaBean.class, GammaBean.class);

		Set<Class<?>> found = scanAnnotated(new ClasspathScanner(List.of()), all);

		Assertions.assertEquals(Set.of(AlphaBean.class, BetaBean.class, GammaBean.class), found);
	}

	@Test
	void annotatedScanVisitsOnlyScopedPackagesOfADirectory() throws IOException {
		Path all = directoryWith("all", AlphaBean.class, BetaBean.class, GammaBean.class);

		Set<Class<?>> found = scanAnnotated(new ClasspathScanner(List.of(BETA)), all);

		Assertions.assertEquals(Set.of(BetaBean.class), found);
	}

	@Test
	void annotatedScanVisitsOnlyScopedPackagesOfAJar() throws IOException {
		Path jar = jarWith("all.jar", AlphaBean.class, BetaBean.class, GammaBean.class);

		Set<Class<?>> found = scanAnnotated(new ClasspathScanner(List.of(ALPHA, GAMMA)), jar);

		Assertions.assertEquals(Set.of(AlphaBean.class, GammaBean.class), found);
	}

	// ---- helpers ----

	private Set<Class<ScopeMarker>> scan(ClasspathScanner scanner, Path... entries) {
		return withClasspath(() -> scanner.findDerivedClasses(ScopeMarker.class, ROOT), entries);
	}

	private Set<Class<?>> scanAnnotated(ClasspathScanner scanner, Path... entries) {
		return withClasspath(() -> scanner.findAllAnnotatedClasses(Injectable.class), entries);
	}

	/** Runs the action with {@code java.class.path} replaced by the given entries and restores it afterwards. */
	private static <R> R withClasspath(Supplier<R> action, Path... entries) {
		String original = System.getProperty("java.class.path");
		System.setProperty("java.class.path", Stream.of(entries).map(Path::toString).collect(Collectors.joining(java.io.File.pathSeparator)));
		try {
			return action.get();
		} finally {
			System.setProperty("java.class.path", original);
		}
	}

	private static <R> R withScopeProperty(String value, Supplier<R> action) {
		String original = System.getProperty(ClasspathScanner.SCOPE_PROPERTY);
		System.setProperty(ClasspathScanner.SCOPE_PROPERTY, value);
		try {
			return action.get();
		} finally {
			if (original == null) {
				System.clearProperty(ClasspathScanner.SCOPE_PROPERTY);
			} else {
				System.setProperty(ClasspathScanner.SCOPE_PROPERTY, original);
			}
		}
	}

	/** Removes everything below the directory (the directory itself stays). */
	private static void deleteContents(Path directory) throws IOException {
		try (Stream<Path> paths = Files.walk(directory)) {
			for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
				if (!path.equals(directory)) {
					Files.delete(path);
				}
			}
		}
	}

	/** A classpath directory holding empty {@code .class} files named after the given classes. */
	private Path directoryWith(String name, Class<?>... classes) throws IOException {
		Path root = Files.createDirectories(temp.resolve(name));
		for (Class<?> clazz : classes) {
			Path file = root.resolve(clazz.getName().replace('.', '/') + ".class");
			Files.createDirectories(file.getParent());
			Files.createFile(file);
		}
		return root;
	}

	/** A jar (written or overwritten) with empty entries named after the given classes. */
	private Path jarWith(String name, Class<?>... classes) throws IOException {
		Path jar = temp.resolve(name);
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
			for (Class<?> clazz : classes) {
				out.putNextEntry(new JarEntry(clazz.getName().replace('.', '/') + ".class"));
				out.closeEntry();
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return jar;
	}
}
