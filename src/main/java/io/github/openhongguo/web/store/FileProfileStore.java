package io.github.openhongguo.web.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.openhongguo.web.config.OpenHongguoProperties;
import io.github.openhongguo.web.model.DeviceProfile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class FileProfileStore implements ProfileStore {
    private final Path profilePath;
    private final ObjectMapper objectMapper;
    private final ReentrantLock lock = new ReentrantLock();

    public FileProfileStore(OpenHongguoProperties properties, ObjectMapper objectMapper) {
        this.profilePath = Path.of(properties.getProfilePath()).toAbsolutePath();
        this.objectMapper = objectMapper;
    }

    @Override
    public Optional<DeviceProfile> load() {
        lock.lock();
        try {
            if (!Files.exists(profilePath)) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(profilePath.toFile(), DeviceProfile.class));
        } catch (IOException e) {
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void save(DeviceProfile profile) {
        lock.lock();
        try {
            Path parent = profilePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = profilePath.resolveSibling(profilePath.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), profile);
            try {
                Files.move(tmp, profilePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, profilePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist device profile to " + profilePath, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void reset() {
        lock.lock();
        try {
            Files.deleteIfExists(profilePath);
        } catch (IOException ignored) {
        } finally {
            lock.unlock();
        }
    }
}
