package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.sumizome.mcreexport.Exporter;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.dimension.DimensionType;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;

/**
 * 维度类型表。
 *
 * 为什么单独导：dimension_type 是**动态注册表**，不在
 * {@code BuiltInRegistries.REGISTRY} 里；而且 configuration 阶段的
 * registry data 包在 known-packs 命中时会发 {@code has_data=false}
 * 的空条目。只靠网络包会拿到 7 个名字、0 份几何数据，客户端就会退回
 * {@code min_y=-64, height=384}，整列方块错位 64 格。
 *
 * 优先从运行中的服务端 {@link MinecraftServer#registryAccess()} 取真实值；
 * 没有服务端实例时退化为扫 jar 里的
 * {@code data/<ns>/dimension_type/*.json} 与
 * {@code resourcepacks/<pack>/data/<ns>/dimension_type/*.json}。
 * 后者只能给出候选值，所以每项都带 {@code source}，供下游判断优先级。
 */
public final class DimensionDump implements Dumper {
	private static final Pattern DIMENSION_JSON = Pattern.compile(
			"^(?:resourcepacks/[^/]+/)?data/([^/]+)/dimension_type/(.+)\\.json$");

	@Override
	public String name() {
		return "dimensions";
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());
		root.addProperty("schema", 1);
		root.addProperty("generated_by", "MCRegistry");

		JsonObject types = new JsonObject();
		Object server = Exporter.currentServer();
		String source = "resource";
		if (server instanceof MinecraftServer ms) {
			source = "runtime";
			dumpRuntime(ms, types);
		}
		if (types.size() == 0) {
			dumpResources(ctx, types);
		}

		root.add("dimension_types", types);
		root.addProperty("dimension_type_count", types.size());
		root.addProperty("source", source);
		root.addProperty("warning", source.equals("runtime")
				? "运行时注册表；这是服务端实际使用的维度类型。"
				: "未拿到运行中的服务端，以下是从 jar 资源扫描的候选值，resourcepacks 可能覆盖 data。");
		return root;
	}

	/** 运行中的服务端：registryAccess 里的才是实际值。 */
	private static void dumpRuntime(MinecraftServer server, JsonObject out) {
		Registry<DimensionType> registry = server.registryAccess()
				.lookupOrThrow(Registries.DIMENSION_TYPE);
		for (Map.Entry<ResourceKey<DimensionType>, DimensionType> e : registry.entrySet()) {
			String id = e.getKey().identifier().toString();
			out.add(id, describe(e.getValue(), "runtime"));
		}
	}

	private static JsonObject describe(DimensionType t, String source) {
		JsonObject o = new JsonObject();
		o.addProperty("min_y", t.minY());
		o.addProperty("height", t.height());
		o.addProperty("logical_height", t.logicalHeight());
		o.addProperty("section_count", t.height() / 16);
		o.addProperty("coordinate_scale", t.coordinateScale());
		o.addProperty("ambient_light", t.ambientLight());
		o.addProperty("has_ceiling", t.hasCeiling());
		o.addProperty("has_skylight", t.hasSkyLight());
		o.addProperty("has_fixed_time", t.hasFixedTime());
		o.addProperty("has_ender_dragon_fight", t.hasEnderDragonFight());
		o.addProperty("source", source);
		return o;
	}

	/** 后备：扫 jar。按 JarScanner 的顺序，后扫描的覆盖先扫描的。 */
	private static void dumpResources(BuildContext ctx, JsonObject out) {
		Map<String, JsonObject> found = new TreeMap<>();
		for (JarScanner.Source src : ctx.jars.openSources()) {
			var entries = src.zip().entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				if (entry.isDirectory()) {
					continue;
				}
				Matcher m = DIMENSION_JSON.matcher(entry.getName());
				if (!m.matches()) {
					continue;
				}
				try (InputStreamReader r = new InputStreamReader(
						src.zip().getInputStream(entry), StandardCharsets.UTF_8)) {
					JsonElement parsed = JsonParser.parseReader(r);
					if (!parsed.isJsonObject()) {
						continue;
					}
					JsonObject o = parsed.getAsJsonObject().deepCopy();
					o.addProperty("source", src.path().getFileName().toString()
							+ "!" + entry.getName());
					found.put(m.group(1) + ":" + m.group(2), o);
				} catch (Throwable ignored) {
					// 坏 JSON 不该让整张表消失；缺项会在校验里暴露。
				}
			}
		}
		for (Map.Entry<String, JsonObject> e : found.entrySet()) {
			out.add(e.getKey(), e.getValue());
		}
	}
}
