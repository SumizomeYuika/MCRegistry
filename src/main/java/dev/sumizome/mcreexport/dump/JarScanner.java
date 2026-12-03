package dev.sumizome.mcreexport.dump;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 把游戏 jar 和所有模组 jar 里的资源路径摊平成一张表。
 *
 * 为什么不用 ResourceManager：它只认当前装载的资源包，服务端根本没有
 * {@code assets/}（那是客户端资源），而贴图、模型、语言文件全在 assets 下。
 * 直接扫 jar 才能服务端/客户端两种模式拿到同样的结果。
 *
 * 优先级：后扫描的覆盖先扫描的（游戏 jar 最先，模组按文件名顺序在后），
 * 与 Fabric 里后加载的模组覆盖前面资源的直觉一致。同名的多份仍可通过
 * {@link #sources(String)} 查到全部来源。
 */
public final class JarScanner implements Closeable {
	/** 一个 jar 的来源描述。 */
	public record Source(Path path, ZipFile zip) {
	}

	private final List<Source> sources = new ArrayList<>();
	/** 资源路径 → 提供它的 jar 下标（后加载的覆盖前面的）。 */
	private final Map<String, Integer> owner = new HashMap<>();

	private JarScanner() {
	}

	// ---------------------------------------------------------------- 发现

	/**
	 * 按以下顺序收集 jar：
	 * <ol>
	 *   <li>{@code -Dmcreexport.jars}（{@link java.io.File#pathSeparator} 分隔）；</li>
	 *   <li>当前 Minecraft 类所在的 jar（客户端模式下就是 versions/&lt;v&gt;/&lt;v&gt;.jar）；</li>
	 *   <li>{@code ./mods/*.jar}；</li>
	 *   <li>{@code ./versions/ * / *.jar}（客户端安装目录）；</li>
	 * </ol>
	 * 找不到就返回空索引，不抛异常——导出别的表照样能跑。
	 */
	public static JarScanner discover() {
		JarScanner scanner = new JarScanner();
		Set<Path> seen = new LinkedHashSet<>();

		String explicit = System.getProperty("mcreexport.jars", "");
		if (!explicit.isBlank()) {
			for (String part : explicit.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
				if (part.isBlank()) {
					continue;
				}
				// 整合包里的 jar 文件名经常带中文，而 JVM 的 sun.jnu.encoding
				// 在 C/POSIX locale 下是 ASCII，Paths.get 会直接抛
				// InvalidPathException —— 一条坏路径不该让整次导出崩掉。
				try {
					addPath(scanner, seen, Paths.get(part));
				} catch (Throwable t) {
					System.err.println("[mcreexport] 跳过无法解析的 jar 路径: " + part);
				}
			}
		}

		try {
			java.security.CodeSource cs = net.minecraft.SharedConstants.class.getProtectionDomain().getCodeSource();
			if (cs != null && cs.getLocation() != null) {
				addPath(scanner, seen, Paths.get(cs.getLocation().toURI()));
			}
		} catch (Throwable ignored) {
			// 拿不到就算了，下面还有目录扫描兜底。
		}

		Path cwd = Paths.get("").toAbsolutePath();
		addGlob(scanner, seen, cwd.resolve("mods"), "*.jar");
		addGlob(scanner, seen, cwd.resolve("versions"), "*/*.jar");
		return scanner;
	}

	private static void addGlob(JarScanner scanner, Set<Path> seen, Path dir, String glob) {
		if (!Files.isDirectory(dir)) {
			return;
		}
		try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
			List<Path> found = new ArrayList<>();
			ds.forEach(found::add);
			found.sort(null);
			for (Path p : found) {
				addPath(scanner, seen, p);
			}
		} catch (IOException ignored) {
			// 目录读不了就跳过。
		}
	}

	private static void addPath(JarScanner scanner, Set<Path> seen, Path path) {
		try {
			// 允许直接给一个目录：CI 里没法用通配符传 --jvm 参数，
			// 写成 ".../client.jar:.../mods" 比让调用方自己拼一长串 jar 更省事。
			if (Files.isDirectory(path)) {
				addGlob(scanner, seen, path, "*.jar");
				return;
			}
			if (!Files.isRegularFile(path) || !path.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
				return;
			}
			Path real = path.toRealPath();
			if (!seen.add(real)) {
				return;
			}
			scanner.index(real);
		} catch (Throwable ignored) {
			// 单个坏 jar 不该影响其它 jar。
		}
	}

	private void index(Path path) {
		ZipFile zip;
		try {
			zip = new ZipFile(path.toFile());
		} catch (IOException e) {
			return;
		}
		int idx = sources.size();
		sources.add(new Source(path, zip));
		var entries = zip.entries();
		while (entries.hasMoreElements()) {
			ZipEntry e = entries.nextElement();
			if (e.isDirectory()) {
				continue;
			}
			String n = e.getName();
			// 只要资源与数据，class 文件没必要进索引。
			if (!n.startsWith("assets/") && !n.startsWith("data/")) {
				continue;
			}
			owner.put(n, idx);
		}
	}

	// ---------------------------------------------------------------- 查询

	public boolean isEmpty() {
		return sources.isEmpty();
	}

	public int jarCount() {
		return sources.size();
	}

	public List<String> jarNames() {
		List<String> names = new ArrayList<>();
		for (Source s : sources) {
			names.add(s.path().getFileName().toString());
		}
		return names;
	}

	/** 所有以 {@code prefix} 开头、{@code suffix} 结尾的资源路径（去重、有序）。 */
	public List<String> paths(String prefix, String suffix) {
		List<String> out = new ArrayList<>();
		for (String p : owner.keySet()) {
			if (p.startsWith(prefix) && p.endsWith(suffix)) {
				out.add(p);
			}
		}
		out.sort(null);
		return out;
	}

	/**
	 * 所有已打开的 jar 句柄（按优先级从低到高）。
	 *
	 * 索引只收 {@code assets/} 与 {@code data/}，但有些导出器要读别的路径
	 * （比如顶层的 {@code fabric.mod.json}）。与其让它们反射我的私有字段，
	 * 不如在这里给一个正规入口。
	 */
	public List<Source> openSources() {
		return List.copyOf(sources);
	}

	/** 同名资源的全部来源 jar（按优先级从低到高）。 */
	public List<String> sources(String path) {
		List<String> out = new ArrayList<>();
		for (int i = 0; i < sources.size(); i++) {
			if (sources.get(i).zip().getEntry(path) != null) {
				out.add(sources.get(i).path().getFileName().toString());
			}
		}
		return out;
	}

	/** 优先级最高的那份资源的 jar 名；没有则 null。 */
	public String sourceJar(String path) {
		Integer idx = owner.get(path);
		if (idx == null) {
			return null;
		}
		return sources.get(idx).path().getFileName().toString();
	}

	public long size(String path) {
		Integer idx = owner.get(path);
		if (idx == null) {
			return -1;
		}
		ZipEntry e = sources.get(idx).zip().getEntry(path);
		return e == null ? -1 : e.getSize();
	}

	/** 读整份资源；任何异常返回 null（调用方自己决定是降级还是报错）。 */
	public byte[] read(String path) {
		Integer idx = owner.get(path);
		if (idx == null) {
			return null;
		}
		ZipEntry e = sources.get(idx).zip().getEntry(path);
		if (e == null) {
			return null;
		}
		try (InputStream in = sources.get(idx).zip().getInputStream(e)) {
			return in.readAllBytes();
		} catch (IOException ex) {
			return null;
		}
	}

	/**
	 * 按优先级从低到高读出同名资源的**每一份**。
	 *
	 * {@link #read} 只返回赢家那份——标签/语言/配方的合并必须看全部来源，
	 * 用错就会把「几个模组各加几条」误读成「整张表被最后一个覆盖」。
	 */
	public List<byte[]> readAll(String path) {
		List<byte[]> out = new ArrayList<>();
		for (Source source : sources) {
			ZipEntry entry = source.zip().getEntry(path);
			if (entry == null) {
				continue;
			}
			try (InputStream in = source.zip().getInputStream(entry)) {
				out.add(in.readAllBytes());
			} catch (IOException ignored) {
				// 单个 jar 读失败不影响其它来源。
			}
		}
		return out;
	}

	public InputStream open(String path) throws IOException {
		Integer idx = owner.get(path);
		if (idx == null) {
			return null;
		}
		ZipEntry e = sources.get(idx).zip().getEntry(path);
		return e == null ? null : sources.get(idx).zip().getInputStream(e);
	}

	public static String sha1(byte[] data) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-1");
			byte[] digest = md.digest(data);
			StringBuilder sb = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				sb.append(Character.forDigit((b >> 4) & 0xF, 16));
				sb.append(Character.forDigit(b & 0xF, 16));
			}
			return sb.toString();
		} catch (Exception e) {
			return null;
		}
	}

	@Override
	public void close() {
		for (Source s : sources) {
			try {
				s.zip().close();
			} catch (IOException ignored) {
				// 关闭失败无所谓，进程马上就退了。
			}
		}
	}
}
