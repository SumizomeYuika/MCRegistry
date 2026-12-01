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
 * 但 server 这一批 entrypoint 自己也是按加载顺序同步跑的，本模组排在前面
 * 的话，后面模组的 onInitializeServer 还没跑。方块注册按规定应该在
 * onInitialize 里做，可现实里总有模组不守规矩。所以先让出 5 秒。
 *
 * 这个等待不会漏东西：注册表在 entrypoint 阶段之后就被冻结了，
 * 之后任何注册都会抛异常，所以「等更久」只会更完整，不会更少。
 *
 * DedicatedServerModInitializer 在 fabric-loader 的 net.fabricmc.api 包里，
 * 属于 Loader 核心，不需要 fabric-api。
 */
public class ServerLateEntry implements net.fabricmc.api.DedicatedServerModInitializer {
	@Override
	public void onInitializeServer() {
		try {
			Thread.sleep(5_000L);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		Exporter.exportAndHalt("server");
	}
}
