package com.ragkb.storage;

import com.ragkb.common.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 本地磁盘存储:./data/files/{yyyy}/{MM}/{sha256}-{unique}.{ext}
 * 每次上传独立落盘,避免并发请求或不同租户共享一个可被补偿删除的文件。
 */
@Slf4j
@Component
public class LocalFileStorage implements FileStorage {

    private final Path root;

    public LocalFileStorage(@Value("${app.storage.root:./data/files}") String rootDir) {
        this.root = Path.of(rootDir).toAbsolutePath().normalize();
    }

    @Override
    public StoredFile store(String digestHex, String extension, InputStream content) {
        Path directory = root.resolve(LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy/MM")));
        Path target = null;
        try {
            Files.createDirectories(directory);
            // createTempFile 原子创建独立文件;只有本次写入完整后,路径才会交给数据库。
            target = Files.createTempFile(directory, digestHex + "-", "." + extension);
            long size = Files.copy(content, target, StandardCopyOption.REPLACE_EXISTING);
            return new StoredFile(relative(target), size);
        } catch (IOException e) {
            if (target != null) {
                delete(relative(target));
            }
            log.error("store file failed: {}", target, e);
            throw new ApiException(500, "文件落盘失败");
        }
    }

    @Override
    public void delete(String storagePath) {
        try {
            Files.deleteIfExists(root.resolve(storagePath));
        } catch (IOException e) {
            // 删除失败不阻断主流程:留下的是孤儿文件,可由对账任务清理
            log.warn("delete file failed: {}", storagePath, e);
        }
    }

    @Override
    public InputStream open(String storagePath) {
        try {
            return Files.newInputStream(root.resolve(storagePath));
        } catch (IOException e) {
            throw new ApiException(404, "文件不存在或已被清理");
        }
    }

    private String relative(Path absolute) {
        return root.relativize(absolute).toString().replace('\\', '/');
    }
}
