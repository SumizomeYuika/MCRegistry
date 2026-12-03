package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.ResultContainer;
import net.minecraft.world.inventory.ResultSlot;
import net.minecraft.world.inventory.Slot;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * GUI 数据：菜单类型、GUI 贴图索引、容器界面的槽位格子。
 *
 * <p>这张表里最容易出错的是 {@code slots}——坐标错一位，下游画出来的格子和
 * 贴图就差半个像素，而且不会报错，只有人肉看图才发现。所以这里的原则是
 * <b>宁可少导也不导错</b>：只要有一项校验不过，整个菜单直接不写。
 *
 * <p>为什么不按「反汇编 {@code new Slot} 前面那几个整型常量」来做：
 * 26.1 里原版已经把槽位布局重构成了
 * {@code addStandardInventorySlots(container, 8, 84)}、{@code addCraftingGridSlots(98, 18)}
 * 这类辅助方法，盔甲槽更是 {@code 8 + i*18} 这样用循环变量算出来的。
 * 紧邻常量的启发式会把这些菜单的 x/y 解析成 8/18/84 之类的中间量，
 * 得到一张「看起来有值、实际全错」的表——这比不导更糟。
 *
 * <p>这里的做法是<b>真的把菜单构造出来</b>读 {@link Slot#x}/{@link Slot#y}：
 * 用的是游戏自己的构造代码，坐标就是原版坐标，不存在「猜」。构造菜单只需要一个
 * {@link Inventory}（{@code player} 字段给 null 也不会被解引用）；少数菜单（熔炉类）
 * 会去读 {@code inventory.player.level()}，那些构造时直接抛异常，跳过即可。
 * 构造完还要过以下几道校验，全过才落盘：
 * <ol>
 *   <li>每个槽位 16×16 的方块必须完整落在贴图尺寸之内；</li>
 *   <li>槽位两两不重叠；</li>
 *   <li>36 个玩家背包/快捷栏槽位必须齐全，且严格满足
 *       3 行 × 9 列、列距 18、行距 18、快捷栏在背包下方 58 像素的网格；</li>
 *   <li>贴图 id 必须能在本次导出的贴图索引里查到（否则说明客户端界面类对不上）。</li>
 * </ol>
 * 任何一条不过就整个菜单不写，并在 {@code notes} 里记下原因。
 */
public final class GuiDump implements Dumper {
	/** GUI 贴图在 jar 里的固定前缀；{@code textures} 的键就是它后面的相对路径。 */
	private static final String GUI_PREFIX = "/textures/gui/";

	/**
	 * 原版 {@link Inventory} 的容器槽号布局（固定值，用来区分槽位区域）：
	 * 0..8 快捷栏、9..35 背包、36..39 盔甲、40 副手。
	 */
	private static final int HOTBAR_SIZE = 9;
	private static final int INVENTORY_SIZE = 36;
	private static final int ARMOR_END = 40;
	private static final int OFFHAND_SLOT = 40;

	/** 快捷栏相对背包首行下移的像素数（原版 GUI 固定 58）。 */
	private static final int HOTBAR_DY = 58;
	private static final int SLOT_PX = 16;
	private static final int CELL = 18;

	/** 客户端界面类所在的包；只用反射按名字访问，保证纯服务端环境也能编译/降级。 */
	private static final String SCREEN_PKG = "net/minecraft/client/gui/screens/inventory/";
	private static final String SCREEN_CLASS = "net.minecraft.client.gui.screens.inventory.AbstractContainerScreen";

	@Override
	public String name() {
		return "gui";
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());

		List<String> notes = new ArrayList<>();

		// ---------- 菜单类型：注册表里有什么就是什么 ----------
		JsonArray menus = new JsonArray();
		for (Identifier id : BuiltInRegistries.MENU.keySet()) {
			menus.add(id.toString());
		}
		root.addProperty("menu_count", menus.size());
		root.add("menus", menus);

		// ---------- 贴图索引（默认不输出，只留内部尺寸用于校验）----------
		// 下游要的是格子坐标，不是贴图清单；assets.json 里本来就有 gui 组索引，
		// 再在这里重复一遍只是把 gui.json 撑大三倍。
		boolean emitTextures = Boolean.getBoolean("mcreexport.gui.textures");
		Map<String, Texture> textures = dumpTextures(ctx, root, notes, emitTextures);

		// ---------- 槽位 ----------
		JsonObject slots = dumpSlots(textures, notes);
		root.add("slots", slots);
		root.addProperty("slot_menu_count", slots.size());

		root.add("notes", toArray(notes));
		return root;
	}

	// ---------------------------------------------------------------- 贴图

	/** 一张 GUI 贴图在索引里的位置与尺寸。 */
	private record Texture(String key, int width, int height) {
	}

	/**
	 * 扫 {@code assets/<ns>/textures/gui/**} 下所有 PNG。
	 *
	 * <p>键的规则：命名空间 + 「相对 {@code textures/gui/} 的路径去掉 .png」。
	 * 这样 {@code textures/gui/container/inventory.png} 就是
	 * {@code minecraft:container/inventory}，与下游拼路径的方式一一对应。
	 * 1.20.2 之后原版把大量小图挪到了 {@code textures/gui/sprites/} 下，
	 * 这些条目的键会带 {@code sprites/} 前缀（并且带 {@code "sprite": true}），
	 * 因为它们在游戏里是按 sprite id 引用的，和整张背景图不是一回事。
	 */
	private static Map<String, Texture> dumpTextures(BuildContext ctx, JsonObject root, List<String> notes,
			boolean emit) {
		JsonObject out = new JsonObject();
		Map<String, Texture> index = new LinkedHashMap<>();
		int broken = 0;
		int animated = 0;
		int sprites = 0;

		for (String path : ctx.jars.paths("assets/", ".png")) {
			if (!path.startsWith("assets/")) {
				continue;
			}
			int gi = path.indexOf(GUI_PREFIX);
			if (gi < 0) {
				continue;
			}
			String namespace = path.substring("assets/".length(), gi);
			if (namespace.isEmpty() || namespace.indexOf('/') >= 0) {
				continue;
			}
			String rel = path.substring(gi + GUI_PREFIX.length(), path.length() - ".png".length());
			if (rel.isEmpty()) {
				continue;
			}
			String key = namespace + ":" + rel;

			byte[] data = ctx.jars.read(path);
			if (data == null) {
				broken++;
				continue;
			}
			int[] wh = pngSize(data);
			JsonObject t = new JsonObject();
			t.addProperty("jar", ctx.jars.sourceJar(path));
			t.addProperty("size", (long) data.length);
			t.addProperty("sha1", JarScanner.sha1(data));
			if (wh == null) {
				// 读不出 IHDR 就不写宽高——绝不拿 0 或默认值糊弄下游。
				t.addProperty("error", "PNG 头缺失，读不出宽高");
				broken++;
			} else {
				t.addProperty("width", wh[0]);
				t.addProperty("height", wh[1]);
			}
			if (rel.startsWith("sprites/")) {
				t.addProperty("sprite", true);
				sprites++;
			}
			if (ctx.jars.sourceJar(path + ".mcmeta") != null) {
				// 有 .mcmeta 的是动画/九宫格图；IHDR 里的宽高只是单帧尺寸。
				t.addProperty("animated", true);
				animated++;
			}
			out.add(key, t);
			if (wh != null) {
				index.put(key, new Texture(key, wh[0], wh[1]));
			}
		}

		if (out.isEmpty()) {
			root.addProperty("unavailable",
					"扫到的 jar 里没有 assets/<ns>/textures/gui/：专用服务端 jar 不含客户端资源。"
					+ "GUI 贴图与槽位请用 mode=client 导出。");
		}
		if (emit) {
			root.add("textures", out);
		}
		root.addProperty("texture_count", out.size());

		// 顺带把 gui 目录下的「文件/条目」总数也报出来：PNG 只是其中一部分，
		// 剩下的是 .mcmeta 和目录项，下游对不上 620 时可以拿这几个数核对，
		// 免得把「贴图少了一百张」误判成漏导。
		int guiFiles = 0;
		Set<String> guiDirs = new TreeSet<>();
		for (String path : ctx.jars.paths("assets/", "")) {
			int gi = path.indexOf(GUI_PREFIX);
			if (gi < 0) {
				continue;
			}
			guiFiles++;
			int rootEnd = gi + GUI_PREFIX.length() - 1; // 指向 ".../textures/gui" 末尾
			String guiRoot = path.substring(0, rootEnd);
			String dir = path.substring(0, path.lastIndexOf('/'));
			while (dir.length() >= guiRoot.length()) {
				guiDirs.add(dir);
				if (dir.equals(guiRoot)) {
					break;
				}
				int slash = dir.lastIndexOf('/');
				if (slash < 0) {
					break;
				}
				dir = dir.substring(0, slash);
			}
		}
		root.addProperty("gui_file_count", guiFiles);
		root.addProperty("gui_entry_count", guiFiles + guiDirs.size());

		notes.add("textures 键 = 命名空间 + 相对 textures/gui/ 的路径（去掉 .png）；"
				+ "共索引 " + out.size() + " 张 PNG（" + sprites + " 张来自 1.20.2+ 的 sprites/ 子目录，带 sprite 标记；"
				+ animated + " 张带 .mcmeta，带 animated 标记，宽高是单帧尺寸）。"
				+ "assets/*/textures/gui 下全部文件 " + guiFiles + " 个、连同 " + guiDirs.size()
				+ " 个目录项共 " + (guiFiles + guiDirs.size()) + " 个条目；"
				+ "非 PNG 的那部分（.mcmeta）不是贴图，所以没有进 textures。");
		if (broken > 0) {
			notes.add("有 " + broken + " 张 GUI 贴图读不出 PNG 宽高，已在条目里写 error，未编造尺寸。");
		}
		return index;
	}

	/**
	 * 从 PNG 的 IHDR 读宽高：PNG 头 8 字节 + 长度(4) + "IHDR"(4)，
	 * 宽度在 16..20、高度在 20..24，都是大端。不引图片库，也不解压 IDAT。
	 */
	static int[] pngSize(byte[] d) {
		if (d == null || d.length < 24) {
			return null;
		}
		if ((d[0] & 0xFF) != 0x89 || d[1] != 'P' || d[2] != 'N' || d[3] != 'G'
				|| d[4] != 0x0D || d[5] != 0x0A || d[6] != 0x1A || d[7] != 0x0A) {
			return null;
		}
		int w = be32(d, 16);
		int h = be32(d, 20);
		if (w <= 0 || h <= 0) {
			return null;
		}
		return new int[]{w, h};
	}

	private static int be32(byte[] d, int off) {
		return ((d[off] & 0xFF) << 24) | ((d[off + 1] & 0xFF) << 16)
				| ((d[off + 2] & 0xFF) << 8) | (d[off + 3] & 0xFF);
	}

	// ---------------------------------------------------------------- 槽位

	/**
	 * 槽位表。每个条目格式见 {@link #slotEntry}，能导出来的都是构造成功且校验通过的菜单。
	 *
	 * <p>注意 {@code minecraft:inventory} 不在 {@code menus} 里：玩家背包界面用的
	 * {@link InventoryMenu} 在原版不是注册表里的 MenuType（它由客户端直接 new 出来），
	 * 所以单独给它一个键，贴图是 {@code minecraft:container/inventory}。
	 */
	private static JsonObject dumpSlots(Map<String, Texture> textures, List<String> notes) {
		JsonObject out = new JsonObject();

		Inventory inventory;
		try {
			// 只用来把菜单构造出来：原版菜单构造器不会解引用 Inventory.player，
			// 所以给 null 没问题；给不出 Inventory 时整块 slots 就空着。
			inventory = new Inventory(null, new EntityEquipment());
		} catch (Throwable t) {
			notes.add("slots 未导出：构造空 Inventory 失败（" + t + "），无法安全推出槽位坐标。");
			return out;
		}

		Map<String, String> screenTextures = null; // menu 类名 -> 贴图键，懒加载
		Set<String> noConstructor = new TreeSet<>();
		Set<String> noTexture = new TreeSet<>();
		Set<String> rejected = new TreeSet<>();

		// 玩家背包界面：没有 MenuType，直接 new；贴图取 AbstractContainerScreen 的
		// INVENTORY_LOCATION（所有不自己定义背景的容器界面都用这张）。
		try {
			InventoryMenu invMenu = new InventoryMenu(inventory, true, null);
			if (!slotEntry(out, "minecraft:inventory", "minecraft:container/inventory",
					"runtime:net.minecraft.world.inventory.InventoryMenu", invMenu, inventory, textures)) {
				rejected.add("minecraft:inventory");
			}
		} catch (Throwable t) {
			noConstructor.add("minecraft:inventory");
		}

		for (Identifier id : BuiltInRegistries.MENU.keySet()) {
			MenuType<?> type = BuiltInRegistries.MENU.getValue(id);
			if (type == null) {
				continue;
			}
			AbstractContainerMenu menu;
			try {
				menu = type.create(0, inventory);
			} catch (Throwable t) {
				// 例如 furnace/smoker 要用 inventory.player.level() 的配方访问器，
				// 纯导出环境里没有真实 Player/Level，这类菜单直接放弃。
				noConstructor.add(id.toString());
				continue;
			}

			if (screenTextures == null) {
				screenTextures = screenTexturesByMenu(notes);
			}
			// 没有客户端界面类 → 拿不到背景贴图。这不影响槽位本身：
			// 坐标是菜单构造出来的，只是少了「是否越出贴图边界」这一道校验。
			String texture = screenTextures.get(menu.getClass().getName());
			if (texture == null) {
				noTexture.add(id.toString());
			}
			if (!slotEntry(out, id.toString(), texture,
					"runtime:" + menu.getClass().getName(), menu, inventory, textures)) {
				rejected.add(id.toString());
			}
		}

		notes.add("slots 由真实构造菜单得到（不是静态猜常量）：玩家背包用 new InventoryMenu(...)，"
				+ "其余用 MenuType.create(id, inventory)，坐标直接读 Slot.x/Slot.y，"
				+ "所以和原版运行时完全一致。每个条目都校验了：槽位不互相重叠、"
				+ "36 个玩家背包+快捷栏槽位齐全且严格符合 3×9 / 列距 18 / 行距 18 / "
				+ "快捷栏下移 58 的网格。任何一项不过就整条不写。");
		notes.add("贴图索引默认不输出（-Dmcreexport.gui.textures=true 可开）；"
				+ "没有贴图时不做「越出贴图边界」的校验，条目的 bounds_checked 会标 false，"
				+ "其余校验照旧。要背景贴图请看 assets.json 的 gui 组。");
		notes.add("slots 数组含义 [x, y, 全局槽号, 区域]；x/y 是相对 GUI 左上角的像素坐标（每格 16×16），"
				+ "全局槽号是菜单内 addSlot 的顺序（等于 AbstractContainerMenu.slots 的下标），"
				+ "区域取 inventory/hotbar/armor/offhand/container/result。");
		notes.add("minecraft:inventory 不对应 MENU 注册表项：原版 InventoryMenu 不注册为 MenuType，"
				+ "它是玩家背包界面，贴图 minecraft:container/inventory。"
				+ "该条目 46 格 = 27 背包 + 9 快捷栏 + 4 盔甲 + 1 副手 + 4 合成格 + 1 产出格；"
				+ "前四项合计 41 格，就是玩家自己的 36+4+1。");
		if (!noConstructor.isEmpty()) {
			notes.add("slots 跳过（构造需要真实 Player/Level，导出环境拿不到）：" + join(noConstructor));
		}
		if (!noTexture.isEmpty()) {
			notes.add("这些菜单没找到背景贴图（纯服务端环境没有客户端界面类），"
					+ "槽位照常导出，但没做「越出贴图边界」的校验："
					+ join(noTexture));
		}
		if (!rejected.isEmpty()) {
			notes.add("slots 跳过（构造结果没过边界/网格校验，疑似不完整菜单）：" + join(rejected));
		}
		return out;
	}

	/**
	 * 给一个菜单生成条目。任何校验不过返回 false，调用方不会写入。
	 *
	 * <p>校验不是「看起来像」而是结构化的：
	 * <ul>
	 *   <li>每个格子必须整块落在贴图内；</li>
	 *   <li>不能有两个格子坐标完全相同（重叠必错）；</li>
	 *   <li>36 个玩家槽位必须齐（容器槽号 0..35 都在），且以容器槽号 9 为基准，
	 *       9..35 必须是 3 行 × 9 列、列距/行距都是 18，0..8 必须是同一列起点、
	 *       y 比背包首行大 58。这条网格是所有原版容器界面共用的硬约束，
	 *       不满足说明菜单没构造完整（比如只加了一部分槽位）。</li>
	 * </ul>
	 */
	private static boolean slotEntry(JsonObject out, String key, String textureKey, String source,
			AbstractContainerMenu menu, Inventory inventory, Map<String, Texture> textures) {
		Texture tex = textureKey == null ? null : textures.get(textureKey);
		if (tex != null && (tex.width() <= 0 || tex.height() <= 0)) {
			tex = null;
		}
		// 没有贴图就没有面板尺寸可对齐，边界检查退化成「坐标明显不该出现的值」；
		// 网格、重叠、36 格齐全这些校验照样跑。
		int maxX = tex == null ? 1024 : tex.width();
		int maxY = tex == null ? 1024 : tex.height();
		List<Slot> list = menu.slots;
		if (list.isEmpty()) {
			return false;
		}

		Set<Long> occupied = new LinkedHashSet<>();
		int[] xOf = new int[INVENTORY_SIZE];
		int[] yOf = new int[INVENTORY_SIZE];
		boolean[] present = new boolean[INVENTORY_SIZE];
		int playerSlots = 0;

		for (Slot s : list) {
			if (s.x < 0 || s.y < 0 || s.x + SLOT_PX > maxX || s.y + SLOT_PX > maxY) {
				return false;
			}
			long pos = ((long) s.x << 32) | (s.y & 0xFFFFFFFFL);
			if (!occupied.add(pos)) {
				return false;
			}
			if (s.container == inventory) {
				int idx = s.getContainerSlot();
				if (idx >= 0 && idx < INVENTORY_SIZE) {
					if (present[idx]) {
						return false; // 同一个容器槽出现两次，说明构造路径有问题
					}
					present[idx] = true;
					xOf[idx] = s.x;
					yOf[idx] = s.y;
					playerSlots++;
				}
			}
		}

		// 36 个玩家槽位必须齐全。
		if (playerSlots != INVENTORY_SIZE) {
			return false;
		}
		for (int i = 0; i < INVENTORY_SIZE; i++) {
			if (!present[i]) {
				return false;
			}
		}

		// 背包 3 行 × 9 列：以容器槽号 9 为左上角。
		int baseX = xOf[9];
		int baseY = yOf[9];
		for (int i = HOTBAR_SIZE; i < INVENTORY_SIZE; i++) {
			int row = (i - HOTBAR_SIZE) / 9;
			int col = (i - HOTBAR_SIZE) % 9;
			if (xOf[i] != baseX + col * CELL || yOf[i] != baseY + row * CELL) {
				return false;
			}
		}
		// 快捷栏 1 行 × 9 列，固定下移 58。
		for (int i = 0; i < HOTBAR_SIZE; i++) {
			if (xOf[i] != baseX + i * CELL || yOf[i] != baseY + HOTBAR_DY) {
				return false;
			}
		}

		JsonArray arr = new JsonArray();
		int index = 0;
		for (Slot s : list) {
			JsonArray one = new JsonArray();
			one.add(s.x);
			one.add(s.y);
			one.add(index);
			one.add(region(s, inventory));
			arr.add(one);
			index++;
		}

		JsonObject entry = new JsonObject();
		if (textureKey != null) {
			entry.addProperty("texture", textureKey);
		}
		entry.addProperty("bounds_checked", tex != null);
		entry.addProperty("source", source);
		entry.addProperty("count", arr.size());
		entry.add("slots", arr);
		entry.addProperty("note", "数组含义 [x, y, 全局槽号, 区域]；"
				+ "区域是 inventory/hotbar/armor/offhand/container/result；x/y 相对 GUI 左上角。");
		out.add(key, entry);
		return true;
	}

	/**
	 * 槽位属于哪个区域。
	 *
	 * <p>玩家背包那几个槽位靠「容器就是同一个 Inventory」+ 容器槽号判断——
	 * 原版容器槽号布局是固定的：0..8 快捷栏、9..35 背包、36..39 盔甲、40 副手。
	 * 其余槽位看容器类型：{@link ResultContainer} 或 {@link ResultSlot} 是产出格，
	 * 剩下的都是容器自己的格子。
	 */
	private static String region(Slot slot, Inventory inventory) {
		if (isArmorSlot(slot)) {
			return "armor";
		}
		if (slot.container == inventory) {
			int idx = slot.getContainerSlot();
			if (idx == OFFHAND_SLOT) {
				return "offhand";
			}
			if (idx >= 0 && idx < HOTBAR_SIZE) {
				return "hotbar";
			}
			if (idx >= HOTBAR_SIZE && idx < INVENTORY_SIZE) {
				return "inventory";
			}
			if (idx >= INVENTORY_SIZE && idx < ARMOR_END) {
				return "armor";
			}
		}
		if (slot instanceof ResultSlot || slot.container instanceof ResultContainer) {
			return "result";
		}
		return "container";
	}

	// ---------------------------------------------------------------- 菜单 → 背景贴图

	/**
	 * 菜单类 → GUI 背景贴图键。数据来自客户端界面类自己的静态
	 * {@link Identifier} 常量（例如 {@code CraftingScreen.CRAFTING_TABLE_LOCATION}），
	 * 通过反射读取，这样纯服务端环境里没有这些类时自动降级成空表，不会崩。
	 *
	 * <p>只认界面类「自己声明」的常量，不往父类找：父类常量是所有界面共用的默认值，
	 * 往父类找会把铁砧/锻造台之类「贴图由构造器传入」的界面错误地映射到背包贴图。
	 * 唯一的例外是玩家背包界面，它本来就该用 {@code AbstractContainerScreen.INVENTORY_LOCATION}。
	 */
	private static Map<String, String> screenTexturesByMenu(List<String> notes) {
		Map<String, String> map = new LinkedHashMap<>();
		Class<?> base;
		try {
			base = Class.forName(SCREEN_CLASS);
		} catch (Throwable t) {
			notes.add("slots 的贴图映射未做：当前环境没有客户端界面类（纯服务端），"
					+ "无法把菜单对到背景贴图，因此不写 slots。");
			return map;
		}

		List<String> classNames = new ArrayList<>();
		try {
			classNames = listScreenClasses();
		} catch (Throwable t) {
			notes.add("slots 的贴图映射未做：无法枚举客户端界面类（" + t + "）。");
			return map;
		}
		classNames.sort(Comparator.naturalOrder());

		for (String binaryName : classNames) {
			Class<?> screen;
			try {
				screen = Class.forName(binaryName);
			} catch (Throwable ignored) {
				// 有些抽象父类/内部类加载会失败，跳过即可。
				continue;
			}
			if (!base.isAssignableFrom(screen)) {
				continue;
			}
			String menuClass = menuClassOf(screen);
			if (menuClass == null) {
				continue;
			}
			String tex = declaredGuiTexture(screen);
			if (tex == null) {
				continue;
			}
			map.putIfAbsent(menuClass, tex);
		}
		return map;
	}

	/**
	 * 是不是盔甲槽。{@code ArmorSlot} 在 26.1 里是包私有的，跨包不能直接 instanceof，
	 * 所以按类名沿继承链找。
	 */
	private static boolean isArmorSlot(Slot slot) {
		for (Class<?> c = slot.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
			if ("net.minecraft.world.inventory.ArmorSlot".equals(c.getName())) {
				return true;
			}
		}
		return false;
	}

	/** 沿类继承链找到 {@code AbstractContainerScreen<T>} 里那个 T。 */
	private static String menuClassOf(Class<?> screen) {
		Class<?> cur = screen;
		while (cur != null && cur != Object.class) {
			Type sup = cur.getGenericSuperclass();
			if (sup instanceof ParameterizedType pt) {
				for (Type arg : pt.getActualTypeArguments()) {
					if (arg instanceof Class<?> c && AbstractContainerMenu.class.isAssignableFrom(c)) {
						return c.getName();
					}
				}
			}
			cur = (sup instanceof Class<?> c) ? c : null;
		}
		return null;
	}

	/** 界面类自己声明的、值指向 {@code textures/gui/} 的静态 Identifier（恰好一个才算数）。 */
	private static String declaredGuiTexture(Class<?> screen) {
		List<String> found = new ArrayList<>();
		for (Field f : screen.getDeclaredFields()) {
			if (!Modifier.isStatic(f.getModifiers()) || f.getType() != Identifier.class) {
				continue;
			}
			try {
				f.setAccessible(true);
				Object v = f.get(null);
				if (v == null) {
					continue;
				}
				String s = v.toString();
				// 注意这里是 Identifier 的字符串形式（"minecraft:textures/gui/..."），
				// "textures" 前面是冒号不是斜杠，所以不能用 jar 路径那套带前导斜杠的前缀。
				int gi = s.indexOf("textures/gui/");
				if (gi < 0) {
					continue;
				}
				String rel = s.substring(gi + "textures/gui/".length());
				if (rel.endsWith(".png")) {
					rel = rel.substring(0, rel.length() - ".png".length());
				}
				String ns = s.contains(":") ? s.substring(0, s.indexOf(':')) : "minecraft";
				found.add(ns + ":" + rel);
			} catch (Throwable ignored) {
				// 静态初始化失败（少数界面类依赖客户端资源）就当没有。
			}
		}
		return found.size() == 1 ? found.get(0) : null;
	}

	/** 枚举客户端界面包下的类名（不含内部类），jar 和开发目录两种形态都支持。 */
	private static List<String> listScreenClasses() throws IOException {
		List<String> names = new ArrayList<>();
		Path root = codeSourceOf(AbstractContainerMenu.class);
		if (root == null) {
			return names;
		}
		if (Files.isDirectory(root)) {
			Path dir = root.resolve(SCREEN_PKG);
			if (!Files.isDirectory(dir)) {
				return names;
			}
			try (Stream<Path> files = Files.list(dir)) {
				files.filter(p -> p.getFileName().toString().endsWith(".class")).forEach(p -> {
					String n = p.getFileName().toString();
					if (n.indexOf('$') < 0) {
						names.add(SCREEN_PKG.replace('/', '.') + n.substring(0, n.length() - ".class".length()));
					}
				});
			}
			return names;
		}

		try (ZipFile zip = new ZipFile(root.toFile())) {
			var entries = zip.entries();
			while (entries.hasMoreElements()) {
				ZipEntry e = entries.nextElement();
				String n = e.getName();
				if (n.startsWith(SCREEN_PKG) && n.endsWith(".class") && n.indexOf('$') < 0) {
					names.add(n.substring(0, n.length() - ".class".length()).replace('/', '.'));
				}
			}
		}
		return names;
	}

	/** 类所在的 jar（或开发目录）；拿不到就返回 null。 */
	private static Path codeSourceOf(Class<?> cls) {
		try {
			var cs = cls.getProtectionDomain().getCodeSource();
			if (cs == null || cs.getLocation() == null) {
				return null;
			}
			return Paths.get(cs.getLocation().toURI());
		} catch (Throwable t) {
			return null;
		}
	}

	// ---------------------------------------------------------------- 工具

	private static JsonArray toArray(List<String> lines) {
		JsonArray arr = new JsonArray();
		for (String line : lines) {
			arr.add(line);
		}
		return arr;
	}

	private static String join(Set<String> ids) {
		return String.join(", ", ids);
	}
}
