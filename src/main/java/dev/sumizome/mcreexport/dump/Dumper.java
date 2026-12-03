package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonObject;

/**
 * 一个导出器只负责一类数据，产出一个 JSON 对象。
 *
 * 为什么要拆开：整份导出有十几张表，其中几张（贴图索引、配方）在整合包里
 * 有几十兆，挤在同一个 JsonObject 里最后才序列化，内存会翻倍。
 * 拆成「一个导出器 → 一个文件」，写盘时可以边算边写，也方便按需开关。
 *
 * 约定：
 * <ul>
 *   <li>{@link #name()} 就是输出文件名（不含 .json），也是 {@code mcreexport.only} 里的开关名；</li>
 *   <li>实现类自己 catch 住单项失败——一张表挂了不该拖垮整次导出，
 *       但也不能静默：要在结果里写 {@code error} 字段，让 verify 脚本能看见；</li>
 *   <li>不要在这里调 {@code System.exit}，退出由 Exporter 统一处理。</li>
 * </ul>
 */
public interface Dumper {
	/** 输出文件名（不含扩展名），同时是 {@code -Dmcreexport.only=} 的筛选键。 */
	String name();

	/** 生成这张表。返回 null 表示这张表在当前环境不适用（比如客户端数据在纯服务端拿不到）。 */
	JsonObject dump(BuildContext ctx) throws Exception;
}
