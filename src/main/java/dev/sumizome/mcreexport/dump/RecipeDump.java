package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 配方表：把 jar 里所有 {@code data/<ns>/recipe/**.json} 原样摊平。
 *
 * 为什么不走 RecipeManager：那需要服务端把数据包完整重载一遍，而导出发生在
 * 入口点，服务端实例还拿不到（见 {@link BuildContext}）；而且服务端解析后的
 * 配方是 Codec 归一化过的，字段顺序、可选字段的默认值都变了，下游想要
 * 「这份配方在文件里到底怎么写的」反而拿不到。直接读原始 JSON 既不需要跑
 * 服务端，也保住了原文件内容。
 *
 * id 规则：{@code data/<ns>/recipe/<path>/<name>.json} → {@code <ns>:<path>/<name>}。
 * 只认 {@code data/<ns>/recipe/} 这一层，{@code data/<ns>/tags/recipe/...} 之类
 * 属于标签而不是配方，自然被排除（它们的第三段是 {@code tags}）。
 *
 * 优先级：同一条配方（同一个路径）在多个 jar 里出现时取优先级最高的那份，
 * 其余来源记在条目的 {@code overrides} 里（低 → 高，最后一项就是赢家），
 * 这样整合包里「哪个模组改了原版配方」还能追出来。
 *
 * 容错：单个文件读不出/解析失败只记一条 {@code broken}，整表照常导出。
 */
public final class RecipeDump implements Dumper {
	/** 没有 {@code type} 字段的配方在 {@code by_type} 里的归类键。 */
	public static final String UNKNOWN_TYPE = "(missing)";

	@Override
	public String name() {
		return "recipes";
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());

		// TreeMap 让输出按配方 id 排序，同一个 jar 跑两遍结果完全一致，方便 diff。
		Map<String, JsonObject> entries = new TreeMap<>();
		List<JsonObject> broken = new ArrayList<>();

		for (String path : ctx.jars.paths("data/", ".json")) {
			String id = recipeId(path);
			if (id == null) {
				continue;
			}

			byte[] raw = ctx.jars.read(path);
			if (raw == null) {
				// 索引里有、读的时候却没了（jar 损坏）：记下来，不能让整表空掉。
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
				broken.add(broken(path, String.valueOf(t)));
				continue;
			}

			JsonObject entry = new JsonObject();
			entry.addProperty("source", ctx.jars.sourceJar(path));
			entry.addProperty("path", path);
			entry.addProperty("type", typeOf(json));
			entry.add("json", json);

			List<String> sources = ctx.jars.sources(path);
			if (sources.size() > 1) {
				// 被覆盖过：把全部来源写出来，赢家是最后一项。
				JsonArray overrides = new JsonArray();
				sources.forEach(overrides::add);
				entry.add("overrides", overrides);
			}
			entries.put(id, entry);
		}

		// by_type 从最终条目统计（而不是从文件统计），覆盖之后的数据才对得上 count。
		Map<String, Integer> byType = new HashMap<>();
		for (JsonObject entry : entries.values()) {
			byType.merge(entry.get("type").getAsString(), 1, Integer::sum);
		}
		JsonObject types = new JsonObject();
		byType.entrySet().stream()
				.sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
						.thenComparing(Map.Entry.comparingByKey()))
				.forEach(e -> types.addProperty(e.getKey(), e.getValue()));

		JsonObject recipes = new JsonObject();
		entries.forEach(recipes::add);

		JsonArray brokenArr = new JsonArray();
		broken.forEach(brokenArr::add);

		root.addProperty("count", entries.size());
		root.addProperty("failed", broken.size());
		root.add("by_type", types);
		root.add("recipes", recipes);
		root.add("broken", brokenArr);
		return root;
	}

	/**
	 * 路径 → 配方 id；不是配方就返回 null。
	 *
	 * {@code parts} 形如 {@code [data, <ns>, recipe, ...余下层级]}，
	 * 余下层级去掉末尾的 {@code .json} 后用 {@code /} 拼回去。
	 */
	static String recipeId(String path) {
		String[] parts = path.split("/");
		if (parts.length < 4 || !"data".equals(parts[0]) || !"recipe".equals(parts[2])) {
			return null;
		}
		if (parts[1].isEmpty()) {
			return null;
		}
		StringBuilder id = new StringBuilder(parts[1]).append(':');
		for (int i = 3; i < parts.length; i++) {
			if (i > 3) {
				id.append('/');
			}
			id.append(parts[i]);
		}
		return id.substring(0, id.length() - ".json".length());
	}

	/** 取 {@code type} 字段；缺失或不是字符串时统一归到 {@link #UNKNOWN_TYPE}。 */
	private static String typeOf(JsonObject json) {
		JsonElement type = json.get("type");
		if (type != null && type.isJsonPrimitive() && type.getAsJsonPrimitive().isString()) {
			return type.getAsString();
		}
		return UNKNOWN_TYPE;
	}

	private static JsonObject broken(String path, String error) {
		JsonObject o = new JsonObject();
		o.addProperty("path", path);
		o.addProperty("error", error);
		return o;
	}
}
