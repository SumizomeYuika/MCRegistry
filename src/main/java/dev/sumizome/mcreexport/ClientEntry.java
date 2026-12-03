package dev.sumizome.mcreexport;

/**
 * 客户端入口。
 *
 * 客户端的 onInitializeClient 也是有顺序的，不能在这里直接导。
 * 和 ServerEntry 一样：只挂兜底计时器，真正的导出交给迟到的入口点。
 *
 * 默认等 180 秒（本地开着游戏时，主菜单出来后再导，免得和资源重载抢）。
 * CI 里跑 headless 客户端时用 {@code -Dmcreexport.delay=15000} 把等待压到
 * 十几秒——不然一次构建要白等三分钟，而且看起来像卡死。
 */
public class ClientEntry implements net.fabricmc.api.ClientModInitializer {
	@Override
	public void onInitializeClient() {
		long delay = 180_000L;
		try {
			delay = Long.getLong("mcreexport.delay", 180_000L);
		} catch (Throwable ignored) {
			// 属性缺失/格式不对就用默认值，不值得因此崩掉客户端。
		}
		Exporter.exportAsFallbackAfter(delay);
	}
}