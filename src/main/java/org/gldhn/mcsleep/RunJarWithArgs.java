package org.gldhn.mcsleep;

import org.gldhn.Main;
import org.gldhn.common;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.gldhn.Main.main;
import static org.gldhn.Main.writeStream;
import static org.gldhn.mcsleep.McServerConfig.port;
import static org.gldhn.mcsleep.McServerNet.GetServerInfo;
import static org.gldhn.mcsleep.config.getWaitingTime;

public class RunJarWithArgs {

    RunJarWithArgs() {
    }
    public static boolean runJar = false;
    public static OutputStream PrInput=null;
    public static boolean restart = false;
    private static Process process;

    private static ScheduledExecutorService scheduler;
    public static boolean start() {
        runJar = true;
        restart = false;
        // 包含所有启动参数的字符串
        String commandString = config.getRunCommand();

        // 将命令字符串分割成列表
        List<String> commandList = parseCommand(commandString);;

        ProcessBuilder processBuilder = new ProcessBuilder(commandList);
        if (config.getForceAnsi()) {
            applyForceAnsi(commandString, commandList, processBuilder);
        }
//        processBuilder.redirectInput(ProcessBuilder.Redirect.INHERIT);
        try {
            // 启动进程
            process = processBuilder.start();
            PrInput = process.getOutputStream();
            // 处理子进程的标准输出
            Thread outputThread = new Thread(() -> readStream(process.getInputStream(), "[SERVER]"));
            outputThread.start();

            // 写入到子进程的标准输入
//            Thread inputThread = new Thread(() -> writeStream(process.getOutputStream()));
//            inputThread.start();


            // 处理子进程的标准错误
            Thread errorThread = new Thread(() -> readStream(process.getErrorStream(), "[ERROR]"));
            errorThread.start();

            // 定时任务线程池
            scheduler = Executors.newScheduledThreadPool(1);

            // 注册关闭钩子
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (process.isAlive()) {
                    process.destroy();
                    try {
                        if (!process.waitFor(5, TimeUnit.SECONDS)) {
                            process.destroyForcibly();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }));

            // 定期向子进程发送输入
            Runnable task = () -> sendInputToProcess(process.getOutputStream());
            if(config.getNoOneClose())
                scheduler.scheduleAtFixedRate(task, 0, getWaitingTime()*60, TimeUnit.SECONDS);

            // 等待进程完成
            int exitCode = process.waitFor();
            common.Logger("子进程退出，退出码：" + exitCode,0);
            runJar = false;
            PrInput = null;
            // 关闭调度器
            if(config.getNoOneClose())
                scheduler.shutdown();

        } catch (IOException | InterruptedException e) {
            e.printStackTrace();
        }
        return restart;
    }
    public static void Rescheduler(){
        if(runJar){
            scheduler.shutdown();
            scheduler = Executors.newScheduledThreadPool(1);
            Runnable task = () -> sendInputToProcess(process.getOutputStream());
            if(config.getNoOneClose())
                scheduler.scheduleAtFixedRate(task, 0, getWaitingTime()*60, TimeUnit.SECONDS);
        }
    }
    public static void stop() {
        try {
            if (process != null && process.isAlive())
                process.destroy();
        } catch (Exception e) {
            e.printStackTrace();
        }
        runJar = false;
        common.Logger("停止子进程",0);
    }
    private static void readStream(InputStream inputStream, String streamType) {
        byte[] buffer = new byte[10240];
        int bytesRead;
        try {
            while ((bytesRead = inputStream.read(buffer)) != -1 && runJar) {
                System.out.write(buffer, 0, bytesRead);
                System.out.flush();
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private static void sendInputToProcess(OutputStream outputStream) {
        int onlinePlayer = GetServerInfo("127.0.0.1", port);
        if(onlinePlayer==0){
            config.setCount(config.getCount()+1);
            common.Logger("onlinePlayer==0 -> count:"+ config.getCount(),3);
        }else{
            config.setCount(0);
        }
        if(config.getCount()< config.getMaxZero()) {
            return;
        }
        try {
            String input = "stop"; // 要发送的内容
            outputStream.write((input+System.lineSeparator()).getBytes());
            outputStream.flush();
            common.Logger("Sent command: " + input.trim(),3);
            restart = true;
        } catch (IOException e) {
            e.printStackTrace();
        }
    }


    // 子进程 stdout 是管道而非终端，服务端的 TerminalConsoleAppender 会因此
    // 自动禁用控制台颜色。强制开启 ANSI 颜色输出；jline 扩展输入保持关闭，
    // 避免干扰管道 stdin 的命令转发与定时 stop。
    private static void applyForceAnsi(String commandString,
                                       List<String> commandList,
                                       ProcessBuilder processBuilder) {
        // 用户已在启动命令里指定 terminal.ansi 时尊重其设置，不注入
        if (commandString.contains("terminal.ansi")) {
            return;
        }
        String ansiArg = "-Dterminal.ansi=true";
        String jlineArg = commandString.contains("terminal.jline")
                ? null : "-Dterminal.jline=false";

        String exe = commandList.isEmpty() ? "" : commandList.get(0);
        String base = exe.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        if (base.equals("java") || base.equals("java.exe")) {
            // 直接启动 JVM：参数插在 java 之后
            // ProcessBuilder 持有同一 list 引用，start() 时读取，插入会生效
            int idx = 1;
            commandList.add(idx++, ansiArg);
            if (jlineArg != null) {
                commandList.add(idx, jlineArg);
            }
        } else {
            // 脚本/包装器：经环境变量传给其中启动的 JVM
            String opts = ansiArg + (jlineArg == null ? "" : " " + jlineArg);
            processBuilder.environment().merge(
                    "JAVA_TOOL_OPTIONS", opts,
                    (old, add) -> old + " " + add);
        }

        String term = processBuilder.environment().get("TERM");
        if (term == null || term.isEmpty() || term.equals("dumb")) {
            processBuilder.environment().put("TERM", "xterm-256color");
        }
    }

    private static List<String> parseCommand(String commandString) {
        List<String> result = new ArrayList<>();
        Matcher matcher = Pattern.compile("\"([^\"]*)\"|\\S+").matcher(commandString);
        while (matcher.find()) {
            // 如果是引号内的匹配，则取第一组，否则整个匹配即为所需的项
            String match = matcher.group(1) != null ? matcher.group(1) : matcher.group(0);
            result.add(match);
        }
        return result;
    }
}



