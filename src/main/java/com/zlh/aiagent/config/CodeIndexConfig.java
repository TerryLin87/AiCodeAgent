package com.zlh.aiagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Data
@Component
@ConfigurationProperties(prefix = "codebase")
public class CodeIndexConfig {
    // 所有子项目的根目录（程序会遍历所有子目录）；由配置提供，避免在代码里写死本机路径
    private String subProjectsPath;

    // 或者直接指定子项目列表
    private List<Map<String,String>> subProjectPaths;

    // 需要排除的目录
    private List<String> excludeDirs = List.of("target", ".git", ".idea", "node_modules", ".settings", "bin", "build");

    // 需要排除的文件
    private List<String> excludeFiles = List.of("package-info.java", "module-info.java");
}
