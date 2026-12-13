package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 通道 / 模组清单：回答「这个整合包或服务端的 bot 能不能进服」。
 *
 * 三块内容，可靠性依次递减，所以各自带证据：
 * <ol>
 *   <li>{@code protocol}：原版协议里固定的一部分标识。自定义通道只有
 *       {@code minecraft:brand} 是写死的；其余条目是「承载任意通道」的包类型
 *       （custom_payload / custom_query / ping），{@code protocol_detail} 里标了
 *       kind=channel 还是 kind=packet，别混着用。</li>
 *   <li>{@code fabric}：fabric-api 的 PayloadTypeRegistry 只可能在运行时存在，
 *       这里**全部用反射**去够，绝不编译期依赖 fabric-api（导出器在没装
 *       fabric-api 的裸 JVM 里也要能跑）。够不到就老实写 available=false + 原因。</li>
 *   <li>{@code mods}：扫所有 jar 顶层的 fabric.mod.json。对「能不能进服」来说
 *       这个比通道更实用——版本对不上（比如服务端要 fabric-api 0.14x，客户端
 *       带的是 0.9x）会直接连不上，而通道名是可协商的。</li>
 * </ol>
 *
 * 静态导出给不出的东西写在 {@code notes} 里，最主要的一条是：服务端真正要求
 * 哪些通道，只有在真正的登录握手（login 阶段的 custom_query，以及 config/play
 * 阶段的 register 列表）里才看得到。
 */
public final class ChannelDump implements Dumper {
	/** fabric-api 的通道注册表；只用字符串引用，编译期不需要它。 */
	private static final String PAYLOAD_REGISTRY =
			"net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry";
	private static final String FABRIC_MOD_JSON = "fabric.mod.json";

	@Override
	public String name() {
		return "channels";
	}

	/** 一条协议标识，附上「它到底是什么」的证据，免得把包类型当成通道用。 */
	private record Proto(String id, String kind, String phase, String direction, String evidence) {
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonArray notes = new JsonArray();
		addStaticNotes(notes);

		// ---- protocol ----
		List<Proto> protos = protocol(notes);
		JsonArray protocolIds = new JsonArray();
		JsonArray detail = new JsonArray();
		for (Proto p : protos) {
			protocolIds.add(p.id());
			JsonObject d = new JsonObject();
			d.addProperty("id", p.id());
			d.addProperty("kind", p.kind());
			d.addProperty("phase", p.phase());
			d.addProperty("direction", p.direction());
			d.addProperty("evidence", p.evidence());
			detail.add(d);
		}

		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());
		root.add("protocol", protocolIds);
		root.add("protocol_detail", detail);
		root.add("fabric", fabric(notes));
		mods(ctx, root, notes);
		root.add("notes", notes);
		return root;
	}

	// ---------------------------------------------------------------- 协议

	private static List<Proto> protocol(JsonArray notes) {
		List<Proto> out = new ArrayList<>();

		// 原版唯一写死的自定义通道：client 在 login 阶段就发 brand，config/play 阶段服务端也会回。
		String brand = channelOf("net.minecraft.network.protocol.common.custom.BrandPayload");
		String brandEvidence = "net.minecraft...custom.BrandPayload.TYPE.id()";
		if (brand == null) {
			brand = "minecraft:brand";
			brandEvidence = "静态常量（BrandPayload 反射取不到）";
			notes.add("BrandPayload.TYPE 反射失败，minecraft:brand 用静态常量填的；若版本改名需人工确认。");
		}
		out.add(new Proto(brand, "channel", "login->config/play", "both", brandEvidence));

		// 承载任意通道名的包：通道名在包体里，所以这不等于「通道」。
		String customPayload = firstNonNull(
				packetId("net.minecraft.network.protocol.common.CommonPacketTypes", "CLIENTBOUND_CUSTOM_PAYLOAD"),
				packetId("net.minecraft.network.protocol.common.CommonPacketTypes", "SERVERBOUND_CUSTOM_PAYLOAD"));
		if (customPayload != null) {
			out.add(new Proto(customPayload, "packet", "config/play", "both",
					"CommonPacketTypes.{CLIENTBOUND,SERVERBOUND}_CUSTOM_PAYLOAD.id()"));
		} else {
			notes.add("取不到 custom_payload 的包类型 id（CommonPacketTypes 反射失败）。");
		}

		// login 阶段的服务器查询：identifier 由服务端自选（代理/登录插件常用）。
		String query = packetId("net.minecraft.network.protocol.login.LoginPacketTypes", "CLIENTBOUND_CUSTOM_QUERY");
		if (query != null) {
			out.add(new Proto(query, "packet", "login", "s2c",
					"LoginPacketTypes.CLIENTBOUND_CUSTOM_QUERY.id()"));
		}
		String queryAnswer = packetId("net.minecraft.network.protocol.login.LoginPacketTypes", "SERVERBOUND_CUSTOM_QUERY_ANSWER");
		if (queryAnswer != null) {
			out.add(new Proto(queryAnswer, "packet", "login", "c2s",
					"LoginPacketTypes.SERVERBOUND_CUSTOM_QUERY_ANSWER.id()"));
		}

		// 通用阶段的往返探针，很多代理用它测延迟/确认链路。
		String ping = packetId("net.minecraft.network.protocol.common.CommonPacketTypes", "CLIENTBOUND_PING");
		if (ping != null) {
			out.add(new Proto(ping, "packet", "config/play", "s2c",
					"CommonPacketTypes.CLIENTBOUND_PING.id()"));
		}
		String pong = packetId("net.minecraft.network.protocol.common.CommonPacketTypes", "SERVERBOUND_PONG");
		if (pong != null) {
			out.add(new Proto(pong, "packet", "config/play", "c2s",
					"CommonPacketTypes.SERVERBOUND_PONG.id()"));
		}
		return out;
	}

	/** 读某个 CustomPacketPayload 实现类的 {@code TYPE.id()}；失败返回 null。 */
	private static String channelOf(String payloadClass) {
		try {
			Class<?> type = Class.forName(payloadClass);
			Object payloadType = type.getField("TYPE").get(null);
			if (payloadType == null) {
				return null;
			}
			Method id = payloadType.getClass().getMethod("id");
			Object value = id.invoke(payloadType);
			return value == null ? null : value.toString();
		} catch (Throwable t) {
			return null;
		}
	}

	/** 读某个包类型常量（{@code PacketType}）的 {@code id()}；失败返回 null。 */
	private static String packetId(String packetTypesClass, String fieldName) {
		try {
			Class<?> type = Class.forName(packetTypesClass);
			Object packetType = type.getField(fieldName).get(null);
			if (packetType == null) {
				return null;
			}
			Method id = packetType.getClass().getMethod("id");
			Object value = id.invoke(packetType);
			return value == null ? null : value.toString();
		} catch (Throwable t) {
			return null;
		}
	}

	private static String firstNonNull(String a, String b) {
		return a != null ? a : b;
	}

	// ---------------------------------------------------------------- fabric

	/**
	 * fabric-api 的通道注册表。全部反射，编译期不依赖 fabric-api。
	 *
	 * 为什么不去读 fabric-loader 的 ModContainer：那需要初始化 loader，
	 * 在导出这种「裸 JVM + Bootstrap」环境里会炸；而 PayloadTypeRegistry 的
	 * six.x 用静态方法（serverboundPlay/clientboundPlay 等）暴露注册表，
	 * 旧版是公开静态字段；两种都试。读不到说明这个环境里没有 fabric-api
	 * （或版本差异太大），如实写原因。
	 */
	private static JsonObject fabric(JsonArray notes) {
		JsonObject fabric = new JsonObject();
		Set<String> playC2S = new LinkedHashSet<>();
		Set<String> playS2C = new LinkedHashSet<>();
		Set<String> configC2S = new LinkedHashSet<>();
		Set<String> configS2C = new LinkedHashSet<>();

		Class<?> registryClass;
		try {
			registryClass = Class.forName(PAYLOAD_REGISTRY);
		} catch (Throwable t) {
			fabric.addProperty("available", false);
			fabric.addProperty("reason", "classpath 上没有 " + PAYLOAD_REGISTRY
					+ "（这组 jar 里没有 fabric-api，或 fabric-api 的类初始化失败: "
					+ t.getClass().getSimpleName() + "）");
			return fabric;
		}

		try {
			// fabric-api 6.x（26.1.2）把四个注册表改成了静态方法，旧的公开
			// 字段 PLAY_C2S / PLAY_S2C / CONFIGURATION_* 已经不存在。两个都试，
			// 这样同一份导出器也能读旧版本。
			collectRegistry(registryClass, "PLAY_C2S", "serverboundPlay", playC2S, notes);
			collectRegistry(registryClass, "PLAY_S2C", "clientboundPlay", playS2C, notes);
			collectRegistry(registryClass, "CONFIGURATION_C2S", "serverboundConfiguration", configC2S, notes);
			collectRegistry(registryClass, "CONFIGURATION_S2C", "clientboundConfiguration", configS2C, notes);
			fabric.addProperty("available", true);
			fabric.add("play_c2s", toArray(playC2S));
			fabric.add("play_s2c", toArray(playS2C));
			fabric.add("config_c2s", toArray(configC2S));
			fabric.add("config_s2c", toArray(configS2C));
			if (playC2S.isEmpty() && playS2C.isEmpty() && configC2S.isEmpty() && configS2C.isEmpty()) {
				notes.add("fabric-api 的 PayloadTypeRegistry 类在，但四个注册表都枚举不出条目："
						+ "注册通常在 ModInitializer 里做，静态导出时还没跑过。");
			}
		} catch (Throwable t) {
			fabric.addProperty("available", false);
			fabric.addProperty("reason", "PayloadTypeRegistry 读取失败: " + t);
		}
		return fabric;
	}

	/**
	 * 从公开字段或静态方法取一个注册表，再捞出已注册的通道 id。
	 *
	 * 26.1.2 的 fabric-api 使用静态方法（serverboundPlay 等），而字段只在
	 * 旧版本存在；这里先字段后方法，兼容两套 API。注册表实例本身实现了
	 * {@code Map} 语义（内部 packetTypes），所以不需要额外按版本判断。
	 */
	private static void collectRegistry(Class<?> registryClass, String fieldName, String methodName,
			Set<String> out, JsonArray notes) {
		Object registry = null;
		Throwable fieldError = null;
		try {
			registry = registryClass.getField(fieldName).get(null);
		} catch (Throwable t) {
			fieldError = t;
		}
		if (registry == null) {
			try {
				Method method = registryClass.getMethod(methodName);
				registry = method.invoke(null);
			} catch (Throwable t) {
				String detail = fieldError == null ? t.toString()
						: fieldError.getClass().getSimpleName() + " / " + t;
				notes.add(PAYLOAD_REGISTRY + "." + fieldName + " 与 " + methodName
						+ "() 都读不到（" + detail + "），这个版本的 fabric-api 结构可能又变了。");
				return;
			}
		}
		collect(registry, fieldName + " / " + methodName, out, notes);
	}

	/**
	 * 从一个注册表实例里捞出已注册的通道 id。
	 *
	 * 先试 Iterable，再反射找内部 {@code Map<Identifier, ...>} 字段；
	 * fabric-api 的 PayloadTypeRegistryImpl 把 id 存在 packetTypes 里。
	 */
	private static void collect(Object registry, String label, Set<String> out, JsonArray notes) {
		if (registry == null) {
			return;
		}

		int before = out.size();
		if (registry instanceof Iterable<?> iterable) {
			for (Object element : iterable) {
				String id = payloadId(element);
				if (id != null) {
					out.add(id);
				}
			}
		}
		if (out.size() == before) {
			Map<?, ?> entries = payloadMap(registry);
			if (entries != null) {
				for (Object key : entries.keySet()) {
					String id = payloadId(key);
					if (id != null) {
						out.add(id);
					}
				}
			}
		}
		if (out.size() == before) {
			notes.add(PAYLOAD_REGISTRY + " [" + label + "] 存在但枚举不出条目："
					+ "fabric-api 内部结构可能变了，或该注册表还没被任何模组注册过。");
		}
	}

	/** 反射拿注册表实例内部第一个 Map 字段（fabric-api 用它存 id → codec）。 */
	private static Map<?, ?> payloadMap(Object registry) {
		for (Class<?> c = registry.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
			for (Field field : c.getDeclaredFields()) {
				if (!Map.class.isAssignableFrom(field.getType())) {
					continue;
				}
				try {
					field.setAccessible(true);
					if (field.get(registry) instanceof Map<?, ?> map) {
						return map;
					}
				} catch (Throwable ignored) {
					// 这个字段读不了就试下一个。
				}
			}
		}
		return null;
	}

	/** 把「Identifier / CustomPayload.Type / 字符串」统一翻成通道 id；翻不出来返回 null。 */
	private static String payloadId(Object element) {
		if (element == null) {
			return null;
		}
		try {
			Method id = element.getClass().getMethod("id");
			if (id.getParameterCount() == 0) {
				Object value = id.invoke(element);
				if (value != null) {
					return value.toString();
				}
			}
		} catch (Throwable ignored) {
			// 没有 id() 就按下面的字符串判断兜底。
		}
		String text = String.valueOf(element);
		return text.indexOf(':') > 0 && text.indexOf('@') < 0 ? text : null;
	}

	private static JsonArray toArray(Set<String> values) {
		JsonArray array = new JsonArray();
		values.stream().sorted().forEach(array::add);
		return array;
	}

	// ---------------------------------------------------------------- 模组

	/**
	 * 扫所有 jar 顶层的 fabric.mod.json。
	 *
	 * 注意：JarScanner 只把 assets/ 与 data/ 下的路径放进索引，fabric.mod.json
	 * 在 jar 根，{@code read(path)} 够不着；它也没有公开 zip 句柄，所以这里读一下
	 * 它自己的 private sources 字段（元素是 public record，本身可以安全访问）。
	 * 读不到就退化成「没有 mods」，并在 notes 里说明，不抛异常。
	 */
	private static void mods(BuildContext ctx, JsonObject root, JsonArray notes) {
		JsonArray mods = new JsonArray();
		int failed = 0;

		List<JarScanner.Source> sources = jarSources(ctx.jars);
		if (sources.isEmpty()) {
			root.add("mods", mods);
			root.addProperty("mods_failed", failed);
			notes.add("拿不到 jar 的 zip 句柄（JarScanner 内部结构变了），本次没有扫 fabric.mod.json。");
			return;
		}

		String gameVersion = metaString(ctx.meta, "name", metaString(ctx.meta, "id", "unknown"));
		List<JsonObject> found = new ArrayList<>();

		for (JarScanner.Source source : sources) {
			String jarName = source.path().getFileName().toString();
			ZipFile zip = source.zip();
			ZipEntry entry = zip.getEntry(FABRIC_MOD_JSON);
			if (entry == null) {
				// 原版游戏 jar 里没有 fabric.mod.json：fabric-loader 运行时会为它合成
				// 一个 id=minecraft 的内置模组。这里照同样的语义补一条，并标 builtin。
				try {
					if (zip.getEntry("net/minecraft/SharedConstants.class") != null) {
						JsonObject builtin = new JsonObject();
						builtin.addProperty("id", "minecraft");
						builtin.addProperty("version", gameVersion);
						builtin.addProperty("name", "Minecraft");
						builtin.addProperty("source", jarName);
						builtin.addProperty("builtin", true);
						found.add(builtin);
						notes.add("原版游戏 jar（" + jarName + "）里没有 fabric.mod.json；"
								+ "id=minecraft 这一条按 fabric-loader 运行时合成的内置模组补的，"
								+ "version 取自 meta（" + gameVersion + "）。");
					}
				} catch (Throwable ignored) {
					// 连 entry 都查不了就算了。
				}
				continue;
			}
			try (InputStream in = zip.getInputStream(entry)) {
				String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
				JsonObject json = ctx.gson.fromJson(text, JsonObject.class);
				if (json == null) {
					throw new IllegalStateException("空文件");
				}
				String id = string(json, "id");
				if (id == null || id.isBlank()) {
					throw new IllegalStateException("缺 id 字段");
				}
				String version = string(json, "version");
				String name = string(json, "name");

				JsonObject mod = new JsonObject();
				mod.addProperty("id", id);
				mod.addProperty("version", version == null ? "unknown" : version);
				mod.addProperty("name", name == null ? id : name);
				String environment = string(json, "environment");
				if (environment != null) {
					mod.addProperty("environment", environment);
				}
				mod.addProperty("source", jarName);
				found.add(mod);

				if (version != null && version.contains("${")) {
					notes.add("模组 " + id + " 的 version 里还有未展开的占位符（" + version
							+ "），这在源码构建的 jar 里很常见，别拿它做版本比对。");
				}
			} catch (Throwable t) {
				failed++;
			}
		}

		// 按 id 排序，输出稳定，方便 diff。
		found.sort(Comparator.comparing(mod -> mod.get("id").getAsString()));
		found.forEach(mods::add);
		root.add("mods", mods);
		root.addProperty("mods_failed", failed);
	}

	/** 读 JarScanner 已打开的 jar 句柄（走公开 API，不再反射私有字段）。 */
	private static List<JarScanner.Source> jarSources(JarScanner scanner) {
		try {
			return scanner.openSources();
		} catch (Throwable ignored) {
			return List.of();
		}
	}

	private static String string(JsonObject json, String key) {
		if (!json.has(key) || json.get(key).isJsonNull()) {
			return null;
		}
		try {
			return json.get(key).getAsString();
		} catch (Throwable t) {
			return null;
		}
	}

	private static String metaString(JsonObject meta, String key, String fallback) {
		String value = string(meta, key);
		return value == null || value.isBlank() ? fallback : value;
	}

	// ---------------------------------------------------------------- 说明

	private static void addStaticNotes(JsonArray notes) {
		notes.add("服务端真正要求哪些自定义通道，只有在真正的握手时才能观测："
				+ "login 阶段服务端用 custom_query 下发一个自选的 identifier（代理/登录插件常用），"
				+ "客户端必须原样回 custom_query_answer；config/play 阶段还有 register 列表、"
				+ "Velocity 的 modern forwarding 等。静态导出只能给出 jar 里声明了什么，给不出对端要什么。");
		notes.add("protocol 里的条目分两类：kind=channel 是固定的自定义通道 id；"
				+ "kind=packet 是协议包类型 id，包体里带的才是任意通道名，别把 packet 当通道去注册。");
		notes.add("26.1 的原版 jar 里已经搜不到 minecraft:register / minecraft:unregister 的字符串，"
				+ "说明原版不再处理这两个通道；旧资料里让 bot 先发 register 的做法对本版本不适用，"
				+ "通道名实际是跟着 custom_payload 包走的（例如 BungeeCord / Velocity 自己处理）。");
		notes.add("mods 只扫顶层 fabric.mod.json；fabric-loader 的 jar-in-jar"
				+ "（META-INF/jars/*.jar）里的模组没有展开，需要的话得递归解包。");
	}
}
