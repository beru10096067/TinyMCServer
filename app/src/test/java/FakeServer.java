import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;

/** 模拟 Minecraft 服务端：按真实格式输出就绪 / 保存日志，并记录收到的命令 */
public class FakeServer {
    private static void record(String s) throws IOException {
        try (FileWriter w = new FileWriter("commands.log", true)) {
            w.write(s + "\n");
        }
    }

    private static void info(String s) {
        System.out.println("[12:00:00] [Server thread/INFO]: " + s);
    }

    public static void main(String[] args) throws Exception {
        File world = new File("world");
        world.mkdirs();
        Files.write(new File(world, "level.dat").toPath(), "dirty".getBytes());
        info("Done (1.0s)! For help, type \"help\"");
        record("READY");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            record(line);
            switch (line) {
                case "stop":
                    info("Stopping server");
                    return;
                case "crash":
                    System.exit(3);
                    return;
                case "save-off":
                    info("Automatic saving is now disabled");
                    break;
                case "save-all flush":
                    Files.write(new File(world, "level.dat").toPath(), "flushed".getBytes());
                    info("Saved the game");
                    break;
                default:
                    break;
            }
        }
    }
}
