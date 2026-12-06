package io.github.openhongguo.web.store;

import io.github.openhongguo.web.model.DeviceProfile;

import java.util.Optional;

public interface ProfileStore {
    Optional<DeviceProfile> load();
    void save(DeviceProfile profile);
    void reset();
}
