package dev.sumizome.mcreexport;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 「主入口点全部跑完」这个确定性时刻的钩子。
 *
 * <p>Hooks.startServer 的实现是：
 *
 * <pre>
 *     loader.invokeEntrypoints("main",   ModInitializer::onInitialize);
 *     loader.invokeEntrypoints("server", DedicatedServerModInitializer::onInitializeServer);
 * </pre>
 *
 * <p>所以本类的 onInitializeServer 一定在**所有**模组的 onInitialize 之后执行。
 * 但此时 {@code MinecraftServer} 实例还没有创建，{@code dimension_type} 这类
 * 动态注册表也还没加载完。为了导出真实的维度几何，这里用反射挂
 * {@code ServerLifecycleEvents.SERVER_STARTED}（不编译依赖 fabric-api，
 * 包里没有 fabric-api 时退回旧行为），等服务端真正起来后再导出并退出。
 *
 * <p>为什么不直接固定等 N 秒：模组包越大，服务端从 entrypoint 到
 * {@code Done} 的时间差得越多；固定等待要么不够，要么 CI 白等。
 */
public class ServerLateEntry implements net.fabricmc.api.DedicatedServerModInitializer {
	@Override
	public void onInitializeServer() {
		try {
			Thread.sleep(5_000L);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}

		if (registerStartedHook()) {
			System.out.println("[mcreexport] 已挂 SERVER_STARTED，等服务端启动后导出维度表");
			return;
		}

		// 没有 fabric-api 或反射失败：保持旧行为，至少把静态注册表和
		// 方块状态表导出来；维度表会退化为扫 jar 的候选值。
		System.out.println("[mcreexport] 无法挂 SERVER_STARTED，立即导出（维度表退化为资源扫描）");
		Exporter.exportAndHalt("server");
	}

	/**
	 * 反射注册 SERVER_STARTED。成功返回 true；fabric-api 不存在或版本不兼容
	 * 返回 false，让调用方走旧路径。
	 */
	private static boolean registerStartedHook() {
		try {
			Class<?> events = Class.forName(
					"net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents");
			Class<?> listener = Class.forName(
					"net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents$ServerStarted");
			Object event = events.getField("SERVER_STARTED").get(null);
			Object proxy = Proxy.newProxyInstance(
					ServerLateEntry.class.getClassLoader(),
					new Class<?>[]{listener},
					(p, method, args) -> {
						if (method.getName().equals("onServerStarted")
								&& args != null && args.length == 1) {
							Exporter.attachServer(args[0]);
							System.out.println("[mcreexport] 服务端已启动，开始导出（含真实维度表）");
							Exporter.exportAndHalt("server-started");
						}
						return null;
					});
			// Event.register(T) 擦除后是 register(Object)；ArrayBackedEvent 是
			// 包私有实现类，直接 getClass().getMethod 会找不到可调用的签名。
			Method register = Class.forName("net.fabricmc.fabric.api.event.Event")
					.getMethod("register", Object.class);
			register.invoke(event, proxy);
			return true;
		} catch (Throwable t) {
			System.out.println("[mcreexport] SERVER_STARTED 反射注册失败: " + t);
			return false;
		}
	}
}
