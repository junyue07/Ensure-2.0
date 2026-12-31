package example.education;

import java.nio.file.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class EducationServer {
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--init-accounts".equals(args[0])) {
            var console = System.console();
            if (console == null) throw new IllegalStateException("请在交互终端中初始化");
            Files.createDirectories(Path.of("local"));
            Accounts.initialize(Path.of("local/accounts.json"), name -> {
                char[] value = console.readPassword("%s password (12-128): ", name);
                if (value == null || value.length < 12 || value.length > 128)
                    throw new IllegalArgumentException("口令长度应为 12 至 128");
                return new String(value);
            });
            return;
        }
        var context = SpringApplication.run(EducationServer.class, args);
        String stop = System.getProperty("education.stopFile");
        if (stop != null) {
            while (context.isActive() && !Files.exists(Path.of(stop))) Thread.sleep(200);
            context.close();
        }
    }
}
