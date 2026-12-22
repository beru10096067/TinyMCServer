import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** 模拟 Forge 安装器：--installServer 时生成 libraries/ 与 unix_args.txt；行为由实例目录里的 mode 文件决定 */
public class FakeForgeInstaller {
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("nogui")) { // 作为启动 jar 运行
            FakeServer.main(args);
            return;
        }
        if (args.length != 2 || !args[0].equals("--installServer")) System.exit(9);
        File dir = new File(args[1]);
        File modeFile = new File(dir, "mode");
        String mode = modeFile.exists() ? new String(Files.readAllBytes(modeFile.toPath())) : "ok";
        System.out.println("Downloading libraries");
        if (mode.equals("silent")) return; // 证书校验失败：什么都不做，返回码 0
        if (mode.equals("hang")) Thread.sleep(600_000);
        File lib = new File(dir, "libraries/server.jar");
        lib.getParentFile().mkdirs();
        File self = new File(FakeForgeInstaller.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.copy(self.toPath(), lib.toPath(), StandardCopyOption.REPLACE_EXISTING);
        if (mode.equals("shim")) { // Forge 1.20.3：没有 unix_args.txt
            Files.copy(self.toPath(), new File(dir, "forge-1.20.1-47.4.0-shim.jar").toPath());
            return;
        }
        File out = new File(dir, "libraries/net/minecraftforge/forge/1.20.1-47.4.0/unix_args.txt");
        out.getParentFile().mkdirs();
        Files.write(out.toPath(), "-cp libraries/server.jar\n-DlibraryDirectory=libraries\nFakeServer\n--launchTarget forgeserver\n".getBytes());
        if (mode.equals("fail")) {
            System.out.println("Failed to download version manifest");
            System.out.println("There was an error during installation");
            System.exit(1);
        }
        System.out.println("The server installed successfully");
    }
}
