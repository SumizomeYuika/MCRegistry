package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 翻译总表：把各命名空间 {@code assets/<ns>/lang/<lang>.json} 合并成一张
 * 「语言 → 翻译键 → 文本」的表。
 *
 * 服务端根本没有 {@code assets/}，所以只能直接扫 jar（见 {@link JarScanner}）。
 * 合并顺序与资源包一致：按 jar 优先级从低到高依次读，同一个键后读到的覆盖先读到的；
 * 原版 jar 最先、模组按文件名顺序在后，因此模组能覆盖原版翻译——这正是整合包里
 * 实际生效的结果。命名空间之间没有额外加权，同一 jar 内按路径顺序处理。
 *
 * 语言列表由 {@code -Dmcreexport.lang} 决定（逗号分隔，默认 {@code en_us}）；
 * 传 {@code *} 表示发现到的全部语言。缺失的语言不造假：给空对象并列进
 * {@code missing_langs}，下游据此决定回退到哪种语言。
 *
 * 冲突只记数量不记内容：整合包里同一个键被两三个模组改写很常见，
 * 把每个键都记下来会让这张表比翻译本身还大，想查细节直接看 {@code sources}。
 */
public final class LangDump implements Dumper {
	/** 默认导出的语言。 */
	public static final String DEFAULT_LANGS = "en_us";

	/**
	 * {@code lang/} 下不是语言代码的文件。
	 *
	 * 原版 26.1 有一份 {@code assets/minecraft/lang/deprecated.json}，它是
	 * 「被删掉/改名的键」清单（结构是 {@code {"removed":[...],"renamed":{...}}}），
	 * 不是语言文件，当成语言导出去只会污染 {@code langs}。
	 */
	private static final Set<String> NOT_LANGUAGES = Set.of("deprecated");

	@Override
	public String name() {
		return "translations";
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());

		// ---- 1. 扫出所有语言文件，按语言代码分组 ----
		Map<String, List<String>> pathsByLang = new TreeMap<>();
		for (String path : ctx.jars.paths("assets/", ".json")) {
			String lang = langOf(path);
			if (lang == null) {
				continue;
			}
			pathsByLang.computeIfAbsent(lang, k -> new ArrayList<>()).add(path);
		}

		// ---- 2. 需要哪些语言 ----
		List<String> wanted = wantedLangs(pathsByLang.keySet());

		// jar 名 → 扫描顺序（小的先读）。同一个 jar 文件名重复时以最后一次为准，
		// 与 JarScanner.sources 取最后一个同名的语义一致。
		List<String> jarNames = ctx.jars.jarNames();
		Map<String, Integer> jarOrder = new HashMap<>();
		for (int i = 0; i < jarNames.size(); i++) {
			jarOrder.put(jarNames.get(i), i);
		}

		// 路径 → jar 优先级（小的先读），只算一次，比较时别反复走 sources()。
		Map<String, Integer> ranks = new HashMap<>();
		for (List<String> files : pathsByLang.values()) {
			for (String path : files) {
				ranks.put(path, rank(ctx, path, jarOrder));
			}
		}

		JsonObject langs = new JsonObject();
		JsonObject counts = new JsonObject();
		JsonObject sources = new JsonObject();
		JsonObject conflicts = new JsonObject();
		JsonObject skippedValues = new JsonObject();
		JsonArray missing = new JsonArray();
		JsonArray broken = new JsonArray();

		for (String lang : wanted) {
			List<String> files = new ArrayList<>(pathsByLang.getOrDefault(lang, List.of()));
			// 低优先级先读，后读的覆盖先读的；同一 jar 内按路径排，保证结果稳定。
			files.sort(Comparator.comparingInt((String p) -> ranks.getOrDefault(p, Integer.MAX_VALUE))
					.thenComparing(Comparator.naturalOrder()));

			// TreeMap：输出按键排序，两种环境跑出来的文件可以逐字节 diff。
			Map<String, String> merged = new TreeMap<>();
			Set<String> conflictKeys = new HashSet<>();
			Set<Integer> contributing = new TreeSet<>();
			int skipped = 0;

			for (String path : files) {
				byte[] raw = ctx.jars.read(path);
				if (raw == null) {
					broken.add(broken(path, "read returned null"));
					continue;
				}
				JsonObject json;
				try {
					JsonElement el = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
					if (!el.isJsonObject()) {
						broken.add(broken(path, "root is not a JSON object"));
						continue;
					}
					json = el.getAsJsonObject();
				} catch (Throwable t) {
					// 某个模组的 lang 写坏了只丢这一个文件，不能连累整张表。
					broken.add(broken(path, String.valueOf(t)));
					continue;
				}

				for (Map.Entry<String, JsonElement> e : json.entrySet()) {
					JsonElement value = e.getValue();
					if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
						// 原版加载器只认字符串；数字/对象一律跳过并计数，别让它变成 "1.0"。
						skipped++;
						continue;
					}
					String old = merged.put(e.getKey(), value.getAsString());
					if (old != null && !old.equals(value.getAsString())) {
						conflictKeys.add(e.getKey());
					}
				}

				for (String jar : ctx.jars.sources(path)) {
					Integer idx = jarOrder.get(jar);
					if (idx != null) {
						contributing.add(idx);
					}
				}
			}

			JsonObject table = new JsonObject();
			merged.forEach(table::addProperty);
			langs.add(lang, table);
			counts.addProperty(lang, merged.size());

			JsonArray srcArr = new JsonArray();
			for (int idx : contributing) {
				srcArr.add(jarNames.get(idx));
			}
			sources.add(lang, srcArr);

			if (!conflictKeys.isEmpty()) {
				conflicts.addProperty(lang, conflictKeys.size());
			}
			if (skipped > 0) {
				skippedValues.addProperty(lang, skipped);
			}
			if (files.isEmpty()) {
				missing.add(lang);
			}
		}

		root.add("langs", langs);
		root.add("count", counts);
		root.add("sources", sources);
		root.add("missing_langs", missing);
		if (!conflicts.isEmpty()) {
			root.add("conflicts", conflicts);
		}
		if (!skippedValues.isEmpty()) {
			root.add("skipped_values", skippedValues);
		}
		if (!broken.isEmpty()) {
			root.add("broken", broken);
		}
		return root;
	}

	/** 请求的语言列表（去重、保序）；{@code *} 展开成扫到的全部语言。 */
	private static List<String> wantedLangs(Set<String> discovered) {
		String spec = System.getProperty("mcreexport.lang", DEFAULT_LANGS).trim();
		Set<String> out = new LinkedHashSet<>();
		if ("*".equals(spec)) {
			out.addAll(discovered);
		} else {
			for (String part : spec.split(",")) {
				String lang = part.trim();
				if (!lang.isEmpty()) {
					out.add(lang);
				}
			}
		}
		return new ArrayList<>(out);
	}

	/**
	 * 一个路径在合并顺序里的位置：以「提供这个文件的最高优先级 jar」为准。
	 *
	 * 同一个路径被多个 jar 覆盖时 {@link JarScanner#read} 只读得到赢家那份，
	 * 所以用 {@link JarScanner#sources} 的最后一项把位置定下来。
	 */
	private static int rank(BuildContext ctx, String path, Map<String, Integer> jarOrder) {
		List<String> sources = ctx.jars.sources(path);
		if (sources.isEmpty()) {
			return Integer.MAX_VALUE;
		}
		return jarOrder.getOrDefault(sources.get(sources.size() - 1), Integer.MAX_VALUE);
	}

	/** {@code assets/<ns>/lang/<lang>.json} → {@code <lang>}；不是语言文件返回 null。 */
	static String langOf(String path) {
		String[] parts = path.split("/");
		if (parts.length != 4 || !"assets".equals(parts[0]) || !"lang".equals(parts[2])) {
			return null;
		}
		String name = parts[3];
		if (!name.endsWith(".json") || name.length() <= ".json".length()) {
			return null;
		}
		String lang = name.substring(0, name.length() - ".json".length());
		return NOT_LANGUAGES.contains(lang) ? null : lang;
	}

	private static JsonObject broken(String path, String error) {
		JsonObject o = new JsonObject();
		o.addProperty("path", path);
		o.addProperty("error", error);
		return o;
	}
}
