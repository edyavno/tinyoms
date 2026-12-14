package com.tinyoms;

import java.nio.file.Files;
import java.nio.file.Path;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        int rc = run(args);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    static int run(String[] args) {
        try {
            if (args.length == 4 && args[0].equals("run")) {
                OrderDriver e = OrderDriver.run(Files.readAllLines(Path.of(args[1])));
                Files.writeString(Path.of(args[2]), e.logText());
                Files.writeString(Path.of(args[3]), e.dump());
                return 0;
            }
            if (args.length == 3 && args[0].equals("replay")) {
                Files.writeString(Path.of(args[2]), OrderDriver.replay(Files.readString(Path.of(args[1]))).dump());
                return 0;
            }
            if (args.length == 4 && args[0].equals("gen")) {
                Gen.write(Long.parseLong(args[1]), Integer.parseInt(args[2]), Path.of(args[3]));
                return 0;
            }
        } catch (Exception ex) {
            System.err.println(ex.getMessage() == null ? ex.toString() : ex.getMessage());
            return 1;
        }
        System.err.println("usage: tinyoms run <in> <log> <dump> | replay <log> <dump> | gen <seed> <n> <out>");
        return 2;
    }
}
