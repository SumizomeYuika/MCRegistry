package dev.sumizome.mcreexport;

/**
 * 「主入口点全部跑完」这个确定性时刻的钩子。
 *
 * Hooks.startServer 的实现是：
 *
 *     loader.invokeEntrypoints("main",   ModInitializer::onInitialize);
 *     loader.invokeEntrypoints("server", DedicatedServerModInitializer::onInitializeServer);
 *
 * 所以本类的 onInitializeServer 一定在**所有**模组的 onInitialize 之后执行，
 * 那时方块注册早已完成、注册表也已冻结。比在后台线程里轮询猜「稳定了没」
 * 靠谱得多——不依赖采样窗口，也不会因为某个模组注册慢而误判。
 *
 * DedicatedServerModInitializer 在 fabric-loader 的 net.fabricmc.api 包里，
 * 属于 Loader 核心，不需要 fabric-api。
 */
public class ServerLateEntry implements net.fabricmc.api.DedicatedServerModInitializer {
	@Override
	public void onInitializeServer() {
		Exporter.exportAndHalt("server");
	}
}
