package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * 客户端资源索引：方块状态、模型、贴图、GUI 贴图（外加 26.1 才有的 items 层）。
 *
 * 为什么直接扫 jar 而不走 ResourceManager：服务端进程里根本没有 assets/，
 * 而这张表的价值恰恰是「服务端也能告诉你某个方块长什么样」。JarScanner
 * 已经把 assets/ 下的路径摊平成一张表，这里只做分组和补元数据。
 *
 * 分组规则（key 都是 {@code <命名空间>:<组内相对路径去掉扩展名>}）：
 * <ul>
 *   <li>{@code blockstates}：{@code assets/<ns>/blockstates/**.json}；</li>
 *   <li>{@code models}：{@code assets/<ns>/models/**.json}；</li>
 *   <li>{@code textures}：{@code assets/<ns>/textures/**}，但 {@code textures/gui/} 单独成组，
 *       不在这里重复计数；</li>
 *   <li>{@code gui}：{@code assets/<ns>/textures/gui/**}；</li>
 *   <li>{@code items}：{@code assets/<ns>/items/**.json}。26.1 把物品的「模型定义」
 *       从 models/item/ 里拆了出来，单独放在 items/ 下：items/ 里是
 *       {@code {"model": {"type": ..., "model": ...}}} 这样的定义，models/item/ 里才是
 *       几何模型本体。两者是两层，不能混成一组；但漏掉 items/ 就等于拿不到
 *       「物品 → 模型/贴图」的入口，所以这里单独给一组，可用
 *       {@code -Dmcreexport.assets.items=false} 关掉。</li>
 * </ul>
 *
 * 其它 assets（font / sounds / shaders / lang / atlases / particles …）不进索引，
 * 只把它们的前缀记到 {@code skipped_prefixes} 里——不静默丢掉，下游能看见
 * 「这里还有东西但没导」。
 */
public final class AssetDump implements Dumper {
	private static final String ASSETS = "assets/";
	/** 26.1 的物品模型定义目录；与 models/item/ 的几何模型是两层东西。 */
	private static final String GROUP_ITEMS = "items";

	@Override
	public String name() {
		return "assets";
	}

	@Override
	public JsonObject dump(BuildContext ctx) throws Exception {
		boolean wantItems = Boolean.parseBoolean(System.getProperty("mcreexport.assets.items", "true"));

		// LinkedHashMap：输出顺序固定，方便 diff 和人工核对。
		Map<String, JsonObject> groups = new LinkedHashMap<>();
		groups.put("blockstates", new JsonObject());
		groups.put("models", new JsonObject());
		groups.put("textures", new JsonObject());
		groups.put("gui", new JsonObject());
		if (wantItems) {
			groups.put(GROUP_ITEMS, new JsonObject());
		}

		TreeSet<String> skippedPrefixes = new TreeSet<>();
		int count = 0;
		int skippedFiles = 0;
		int duplicates = 0;
		int unreadable = 0;
		int copyFailed = 0;
		long totalBytes = 0L;
		int copied = 0;

		for (String path : ctx.jars.paths(ASSETS, "")) {
			int nsEnd = path.indexOf('/', ASSETS.length());
			if (nsEnd <= ASSETS.length() || nsEnd + 1 >= path.length()) {
				// assets/ 下直接放文件（没有命名空间目录）不属于任何一组。
				continue;
			}
			String ns = path.substring(ASSETS.length(), nsEnd);
			String sub = path.substring(nsEnd + 1);

			String group = groupOf(sub, wantItems);
			if (group == null) {
				skippedFiles++;
				skippedPrefixes.add(ASSETS + ns + "/" + topSegment(sub));
				continue;
			}

			String key = ns + ":" + withoutExtension(relativeTo(sub, group));
			JsonObject bucket = groups.get(group);
			if (bucket.has(key)) {
				// 同组里 x.png 与 x.ogg 之类去掉扩展名后撞车：保留先出现的那份（路径有序，
				// 结果确定），只计数，不覆盖也不抛异常。
				duplicates++;
				continue;
			}

			// ---- 元数据：jar / size / sha1 ----
			String jarName = ctx.jars.sourceJar(path);
			long size = ctx.jars.size(path);
			byte[] bytes = null;
			try {
				bytes = ctx.jars.read(path);
			} catch (Throwable ignored) {
				// 单个文件读坏不该拖垮整张表，下面按「读不到」处理。
			}
			if (bytes != null && size < 0) {
				size = bytes.length;
			}

			JsonObject entry = new JsonObject();
			if (jarName != null) {
				entry.addProperty("jar", jarName);
			}
			entry.addProperty("size", Math.max(size, 0L));
			if (bytes != null) {
				String sha1 = JarScanner.sha1(bytes);
				if (sha1 != null) {
					entry.addProperty("sha1", sha1);
				}
			} else {
				unreadable++;
			}
			bucket.add(key, entry);
			count++;
			totalBytes += Math.max(size, 0L);

			// ---- 可选：把文件本体也复制出去，保留原始目录结构 ----
			if (ctx.copyAssets && bytes != null) {
				Path target = ctx.outDir.resolve(path);
				try {
					Path parent = target.getParent();
					if (parent != null) {
						Files.createDirectories(parent);
					}
					Files.write(target, bytes);
					copied++;
				} catch (Throwable t) {
					copyFailed++;
				}
			}
		}

		JsonObject index = new JsonObject();
		JsonObject groupCounts = new JsonObject();
		groups.forEach((name, bucket) -> {
			index.add(name, bucket);
			groupCounts.addProperty(name, bucket.size());
		});

		JsonArray skipped = new JsonArray();
		skippedPrefixes.forEach(skipped::add);

		JsonArray jarArray = new JsonArray();
		ctx.jars.jarNames().forEach(jarArray::add);

		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());
		root.add("jars", jarArray);
		root.addProperty("count", count);
		root.addProperty("total_bytes", totalBytes);
		if (ctx.copyAssets) {
			root.addProperty("copied", copied);
		}
		if (count == 0) {
			// 专用服务端 jar 里根本没有 assets/（资源全在客户端 jar）。
			// 与其产出一张"看着成功、其实全空"的表让下游踩坑，
			// 不如显式说明为什么空、以及怎么才能拿到。
			root.addProperty("unavailable",
					"扫到的 jar 里没有任何 assets/ 条目：专用服务端 jar 不含客户端资源。"
					+ "要拿到资源索引请用 mode=client 导出，"
					+ "或用 -Dmcreexport.jars=<客户端 jar> 补一份客户端 jar。");
		}
		root.add("index", index);
		root.add("group_counts", groupCounts);
		root.add("skipped_prefixes", skipped);
		root.addProperty("skipped_count", skippedFiles);
		if (duplicates > 0) {
			root.addProperty("duplicate_keys", duplicates);
		}
		if (unreadable > 0) {
			root.addProperty("unreadable", unreadable);
		}
		if (copyFailed > 0) {
			root.addProperty("copy_failed", copyFailed);
		}
		if (count == 0) {
			root.addProperty("warning", ctx.jars.jarCount() == 0
					? "没有索引到任何 jar：JarScanner 是空的（-Dmcreexport.jars 或 mods/ 目录没配好？）"
					: "索引到 jar 但其中没有任何 assets/ 资源（只有服务端 jar？）");
		}
		return root;
	}

	// ---------------------------------------------------------------- 分组

	/** 子路径 → 组名；不属于任何组返回 null（会被记进 skipped_prefixes）。 */
	private static String groupOf(String sub, boolean wantItems) {
		if (sub.startsWith("blockstates/") && sub.endsWith(".json")) {
			return "blockstates";
		}
		if (sub.startsWith("models/") && sub.endsWith(".json")) {
			return "models";
		}
		// gui 必须排在 textures 前面：它是 textures 的子集，先判掉才不会重复计数。
		if (sub.startsWith("textures/gui/")) {
			return "gui";
		}
		if (sub.startsWith("textures/")) {
			return "textures";
		}
		if (wantItems && sub.startsWith("items/") && sub.endsWith(".json")) {
			return GROUP_ITEMS;
		}
		return null;
	}

	/** 去掉组前缀后的相对子路径，作为 key 的命名空间后半段。 */
	private static String relativeTo(String sub, String group) {
		return switch (group) {
			case "blockstates" -> sub.substring("blockstates/".length());
			case "models" -> sub.substring("models/".length());
			// gui 的 key 相对 textures/gui/，与示例里 minecraft:container/inventory 一致。
			case "gui" -> sub.substring("textures/gui/".length());
			case "textures" -> sub.substring("textures/".length());
			case GROUP_ITEMS -> sub.substring("items/".length());
			default -> sub;
		};
	}

	/**
	 * 去掉最后一个扩展名。
	 *
	 * 注意只去一段：{@code stone.png.mcmeta} 会变成 {@code stone.png}，与
	 * {@code stone.png} 生成的 {@code stone} 是两个不同的 key，不会互相覆盖。
	 */
	private static String withoutExtension(String path) {
		int slash = path.lastIndexOf('/');
		int dot = path.lastIndexOf('.');
		return dot > slash ? path.substring(0, dot) : path;
	}

	/** 跳过项的前缀：第一层目录；直接放在命名空间下的单文件就用文件名本身。 */
	private static String topSegment(String sub) {
		int slash = sub.indexOf('/');
		return slash < 0 ? sub : sub.substring(0, slash);
	}
}
