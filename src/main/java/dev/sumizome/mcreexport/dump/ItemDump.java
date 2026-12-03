package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Rarity;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 物品表：注册 id、堆叠/耐久/稀有度，以及**默认数据组件**。
 *
 * 26.x 起物品的属性（最大堆叠、耐久、稀有度、食物、附魔光效……）不再是
 * Item 上的字段，而是一张 {@link DataComponentMap}。所以这里不再像老版本那样
 * 逐个手写字段，而是把默认组件整张导出来，用**组件自己的 codec**编码：
 * <pre>
 * "minecraft:diamond_sword": {
 *   "id": 937,                       // BuiltInRegistries.ITEM.getId(item)，26.1.2 实测值
 *   "max_stack": 1,
 *   "max_damage": 1561,
 *   "rarity": "common",
 *   "components": {"minecraft:max_damage": 1561, "minecraft:rarity": "common", ...}
 * }
 * </pre>
 *
 * 关键点有三个，踩过才知道：
 * <ol>
 *   <li><b>不读 {@code Item#components()}。</b>26.x 把组件挂在
 *       {@code Holder.Reference} 上，{@code Item#components()} 只是转发给 holder。
 *       裸 {@code Bootstrap.bootStrap()} 之后组件还没绑定，直接读会 NPE
 *       「Components not bound yet」；而绑定又要按服务端加载的数据包来，
 *       客户端/裸 JVM 里根本没有。所以这里改为自己把
 *       {@code BuiltInRegistries.DATA_COMPONENT_INITIALIZERS} 跑一遍，拿到
 *       「注册项 → 默认组件」的表（见 {@link #componentMaps()}）——
 *       这也是原版 {@code ReloadableServerResources} 在启动时做的事。</li>
 *   <li><b>初始化需要带标签的动态注册表。</b>{@code fireResistant()} 之类的初始化器会
 *       查 {@code minecraft:damage_type#minecraft:is_fire} 标签，只用
 *       {@code RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY)}
 *       会抛「Missing tag」。{@link VanillaRegistries#createLookup()} 是数据生成器
 *       用的那套完整注册表视图（含动态注册表与标签），正好拿来当 provider。</li>
 *   <li><b>编码要同一个注册表视图。</b>{@link BuildContext#ops} 只绑了
 *       {@code BuiltInRegistries}，没有动态注册表（唱片机歌曲、鸡的变种、
 *       伤害类型……）也没有标签绑定，唱片、盾牌、远古残骸这些组件一编码就失败。
 *       而且 {@code Holder} 的 {@code canSerializeIn} 校验的是<b>持有者身份</b>：
 *       值来自哪个 provider，就得用哪个 provider 的
 *       {@code createSerializationContext}，否则报
 *       「not valid in current registry set」。
 *       所以本导出器的值表与编码上下文都取自同一个 {@link #registryView()}，
 *       见 {@link #richOps()}。</li>
 * </ol>
 *
 * 编码失败不丢整个物品：该组件写进 {@code component_errors}，其余照常导出。
 */
public final class ItemDump implements Dumper {
	/** 完整注册表视图（懒加载）：初始化组件、造编码上下文都用它，保证同源。 */
	private static volatile HolderLookup.Provider registryView;
	private static volatile boolean registryViewAttempted = false;

	/** 从完整视图造出来的编码上下文（懒加载）；造不出来就退回 ctx.ops。 */
	private static volatile RegistryOps<JsonElement> richOps;
	private static volatile boolean richOpsAttempted = false;

	/** 物品注册名 → 默认组件表（懒加载），来自 DATA_COMPONENT_INITIALIZERS。 */
	private static volatile Map<String, DataComponentMap> componentMaps;
	private static volatile boolean componentMapsAttempted = false;

	@Override
	public String name() {
		return "items";
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());

		Map<String, DataComponentMap> componentMaps = componentMaps();

		JsonObject items = new JsonObject();
		int ok = 0;
		int failed = 0;
		int componentCount = 0;
		int componentErrors = 0;

		// 注册表迭代顺序是注册顺序，不同版本/不同整合包不保证稳定。
		// 按 id 字符串排序，产出的文件才能 diff、才能缓存放心用。
		for (String key : sortedIds()) {
			Identifier id;
			Item item;
			try {
				id = Identifier.parse(key);
				item = BuiltInRegistries.ITEM.getValue(id);
			} catch (Throwable t) {
				items.add(key, error(t));
				failed++;
				continue;
			}
			if (item == null) {
				continue;
			}
			try {
				JsonObject one = one(ctx, item, key, componentMaps);
				items.add(key, one);
				ok++;
				componentCount += one.getAsJsonObject("components").size();
				JsonObject errs = one.getAsJsonObject("component_errors");
				if (errs != null) {
					componentErrors += errs.size();
				}
			} catch (Throwable t) {
				// 单个物品出问题就记一条，别让整张表空掉。
				items.add(key, error(t));
				failed++;
			}
		}

		root.add("items", items);
		root.addProperty("count", ok);
		if (failed > 0) {
			root.addProperty("failed", failed);
		}
		// 这两个统计给 verify 用：编码失败率一旦上去了就是 codec 用法不对。
		root.addProperty("component_count", componentCount);
		if (componentErrors > 0) {
			root.addProperty("component_error_count", componentErrors);
		}
		return root;
	}

	/** 一个物品：便捷字段 + 全量默认组件。 */
	private static JsonObject one(BuildContext ctx, Item item, String key,
			Map<String, DataComponentMap> componentMaps) {
		JsonObject o = new JsonObject();
		o.addProperty("id", BuiltInRegistries.ITEM.getId(item));

		// 优先用初始化器算出来的表；极少数不走 Item.Properties 注册的物品
		// 才退回 holder 上已绑定的组件（服务端里能读到，裸 JVM 里读不到）。
		DataComponentMap components = componentMaps.get(key);
		if (components == null) {
			components = item.components();
		}

		// ---- 便捷字段：直接从组件里取，取不到就不写 ----
		// max_stack 在 26.x 是显式组件（所有原版物品都有）。缺省语义就是
		// Item#getDefaultMaxStackSize() 里的 getOrDefault(..., 1)，
		// 也就是「不可堆叠」，不能拿 64 当兜底。
		Integer maxStack = components.get(DataComponents.MAX_STACK_SIZE);
		if (maxStack == null) {
			maxStack = 1;
		}
		o.addProperty("max_stack", maxStack);

		Integer maxDamage = components.get(DataComponents.MAX_DAMAGE);
		if (maxDamage != null) {
			o.addProperty("max_damage", maxDamage);
		}

		Rarity rarity = components.get(DataComponents.RARITY);
		if (rarity == null) {
			rarity = Rarity.COMMON;
		}
		o.addProperty("rarity", rarity.getSerializedName());

		// ---- 全量组件 ----
		// 按组件 id 排序，理由同上；失败单独收集，不打断其它组件。
		Map<String, JsonElement> encoded = new TreeMap<>();
		Map<String, String> errors = new TreeMap<>();

		for (TypedDataComponent<?> component : components) {
			DataComponentType<?> type = component.type();
			// isTransient 的组件按定义就不落盘（原版写物品 JSON 时也会过滤掉），
			// 导出去只会让下游误以为它是持久化字段。
			if (type.isTransient()) {
				continue;
			}
			String name = componentName(type);
			try {
				JsonElement value = encodeComponent(type, component.value(), ctx);
				if (value != null) {
					encoded.put(name, value);
				} else {
					errors.put(name, "codec 返回空结果");
				}
			} catch (Throwable t) {
				errors.put(name, String.valueOf(t));
			}
		}

		JsonObject comps = new JsonObject();
		encoded.forEach(comps::add);
		o.add("components", comps);

		if (!errors.isEmpty()) {
			JsonObject errs = new JsonObject();
			errors.forEach((k, v) -> errs.addProperty(k, truncate(v)));
			o.add("component_errors", errs);
		}
		return o;
	}

	/**
	 * 用组件自己的 codec 编码。
	 *
	 * 泛型这里必须用 raw type：{@code TypedDataComponent<?>} 的
	 * {@code type()} 与 {@code value()} 各自捕获一个通配符，javac 不认为
	 * 它们是同一个 T，直接调 {@code codec().encodeStart(ops, value())} 会报
	 * 「Object cannot be converted to CAP#1」。
	 *
	 * 先用完整注册表视图的 ops，再用 {@link BuildContext#ops} 兜底：后者对
	 * 纯原版组件也够用，万一完整视图造不出来（比如 mod 环境下的极端情况）
	 * 至少还能导出一部分，而不是整张表只有错误。
	 */
	private static JsonElement encodeComponent(DataComponentType<?> type, Object value, BuildContext ctx) {
		String richError = null;
		RegistryOps<JsonElement> rich = richOps();
		if (rich != null) {
			DataResult<JsonElement> result = rawEncode(type, value, rich);
			if (result.result().isPresent()) {
				return result.result().get();
			}
			richError = messageOf(result);
		}
		DataResult<JsonElement> result = rawEncode(type, value, ctx.ops);
		if (result.result().isPresent()) {
			return result.result().get();
		}
		String message = messageOf(result);
		throw new IllegalStateException(richError == null ? message : message + "（完整注册表视图: " + richError + "）");
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static DataResult<JsonElement> rawEncode(DataComponentType<?> type, Object value,
			com.mojang.serialization.DynamicOps<JsonElement> ops) {
		Codec codec = type.codec();
		if (codec == null) {
			throw new IllegalStateException("组件没有 codec: " + componentName(type));
		}
		return codec.encodeStart(ops, value);
	}

	private static String messageOf(DataResult<?> result) {
		return result.error().map(DataResult.Error::message).orElse("未知编码错误");
	}

	/** 组件注册名；理论上都注册过，兜底给个能定位的占位符。 */
	private static String componentName(DataComponentType<?> type) {
		Identifier key = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type);
		return key != null ? key.toString() : "unregistered:" + Integer.toHexString(System.identityHashCode(type));
	}

	/**
	 * 物品注册名 → 默认组件表。
	 *
	 * 原版 {@code ReloadableServerResources} 也是先把
	 * {@code DATA_COMPONENT_INITIALIZERS} 跑一遍再绑定到 holder 上的；区别是
	 * 我们只取 {@code forEach} 出来的 (holder, map) 对，<b>不去改动 holder</b>。
	 * 这样做有两个好处：
	 * <ul>
	 *   <li>裸 JVM 里也能读组件（不用先 bind，也就没有「Components not bound yet」）；</li>
	 *   <li>值一定来自 {@link #registryView()}，与 {@link #richOps()} 同源，
	 *       {@code Holder.canSerializeIn} 校验才过得去。</li>
	 * </ul>
	 *
	 * 拿不到完整视图（比如某些 mod 环境）时返回空表，调用方再逐项退回
	 * {@code Item#components()}——那时只能依赖运行环境已经绑好组件。
	 */
	private static Map<String, DataComponentMap> componentMaps() {
		if (componentMapsAttempted) {
			return componentMaps;
		}
		synchronized (ItemDump.class) {
			if (componentMapsAttempted) {
				return componentMaps;
			}
			componentMapsAttempted = true;
			Map<String, DataComponentMap> maps = new TreeMap<>();
			HolderLookup.Provider provider = registryView();
			if (provider == null) {
				componentMaps = maps;
				return maps;
			}
			try {
				for (DataComponentInitializers.PendingComponents<?> pending
						: BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(provider)) {
					// build 会给每个注册表都产出一个 PendingComponents，
					// 这里只要物品注册表的那一份。
					if (!Registries.ITEM.equals(pending.key())) {
						continue;
					}
					pending.forEach((holder, components) ->
							maps.put(holder.key().identifier().toString(), components));
				}
			} catch (Throwable t) {
				// 初始化失败不是致命的：下面每个物品会各自记 error，
				// 整张表不会因此变空，也不会静默。
				System.err.println("[mcreexport] items: 数据组件初始化失败，将退回 holder 上的组件: " + t);
			}
			componentMaps = maps;
			return maps;
		}
	}

	/**
	 * 完整注册表视图（含动态注册表与标签），拿不到返回 null。
	 *
	 * 用 {@link VanillaRegistries#createLookup()}：它就是数据生成器构造注册表
	 * 的那条路径，不依赖服务端实例——BuildContext 刻意不持有 MinecraftServer。
	 * 耗时在 1 秒量级，且整个导出只做一次（整个 JVM 静态缓存）。
	 *
	 * 注意：这里只有原版数据。整合包的动态注册表（mod 的附魔、伤害类型等）
	 * 不在其中，这类组件编码仍会失败并落进 {@code component_errors}，
	 * 属于已知限制（没有服务端就看不到数据包注册表）。
	 */
	private static HolderLookup.Provider registryView() {
		if (registryViewAttempted) {
			return registryView;
		}
		synchronized (ItemDump.class) {
			if (registryViewAttempted) {
				return registryView;
			}
			registryViewAttempted = true;
			try {
				registryView = VanillaRegistries.createLookup();
			} catch (Throwable t) {
				System.err.println("[mcreexport] items: 构建完整注册表视图失败，退回 BuildContext 的注册表: " + t);
			}
			return registryView;
		}
	}

	/**
	 * 编码用的 ops：从完整注册表视图建，带动态注册表和标签上下文。
	 *
	 * 关键：必须用 {@code Provider#createSerializationContext}，不能自己
	 * {@code RegistryOps.create(JsonOps, ...)}——这个 provider 不是
	 * RegistryAccess，而且手搭的 ops 会让 {@code Holder.canSerializeIn}
	 * 判定失败（报「not valid in current registry set」）。
	 */
	private static RegistryOps<JsonElement> richOps() {
		if (richOpsAttempted) {
			return richOps;
		}
		synchronized (ItemDump.class) {
			if (richOpsAttempted) {
				return richOps;
			}
			richOpsAttempted = true;
			HolderLookup.Provider provider = registryView();
			if (provider != null) {
				try {
					richOps = provider.createSerializationContext(JsonOps.INSTANCE);
				} catch (Throwable t) {
					System.err.println("[mcreexport] items: 创建完整编码上下文失败，退回 BuildContext: " + t);
				}
			}
			return richOps;
		}
	}

	/** 所有物品注册名，排序后返回。 */
	private static Collection<String> sortedIds() {
		Set<String> ids = new TreeSet<>();
		for (Identifier id : BuiltInRegistries.ITEM.keySet()) {
			ids.add(id.toString());
		}
		return ids;
	}

	private static JsonObject error(Throwable t) {
		JsonObject err = new JsonObject();
		err.addProperty("error", truncate(String.valueOf(t)));
		return err;
	}

	/** 错误信息可能很长（codec 会把整条路径打出来），截断避免文件爆炸。 */
	private static String truncate(String s) {
		return s.length() <= 500 ? s : s.substring(0, 500) + "…";
	}
}
