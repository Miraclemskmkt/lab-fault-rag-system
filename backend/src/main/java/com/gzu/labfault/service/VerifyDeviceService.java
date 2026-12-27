package com.gzu.labfault.service;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.gzu.labfault.entity.VerifyDevice;
import com.gzu.labfault.mapper.VerifyDeviceMapper;

/**
 * 临时验证用 Service：打通 实体 → Mapper → MySQL 的完整链路。
 *
 * <p>正式业务 Service 会按领域拆分（设备、工单、知识库等），本类只是分层样例，
 * 临时验证表清理后一并删除。</p>
 */
@Service
public class VerifyDeviceService {

    private final VerifyDeviceMapper mapper;

    public VerifyDeviceService(VerifyDeviceMapper mapper) {
        this.mapper = mapper;
    }

    /** 新增：主键由雪花算法生成，时间戳由应用侧写入，不依赖数据库默认值。 */
    public VerifyDevice create(String deviceCode, String deviceName, String status) {
        LocalDateTime now = nowWithoutNanos();
        VerifyDevice device = new VerifyDevice();
        device.setDeviceCode(deviceCode);
        device.setDeviceName(deviceName);
        device.setStatus(status);
        device.setCreatedAt(now);
        device.setUpdatedAt(now);
        mapper.insert(device);
        return device;
    }

    public Optional<VerifyDevice> findById(Long id) {
        return Optional.ofNullable(mapper.selectById(id));
    }

    public Optional<VerifyDevice> findByCode(String deviceCode) {
        return Optional.ofNullable(mapper.selectOne(
                Wrappers.<VerifyDevice>lambdaQuery().eq(VerifyDevice::getDeviceCode, deviceCode)));
    }

    public List<VerifyDevice> listByStatus(String status) {
        return mapper.selectList(
                Wrappers.<VerifyDevice>lambdaQuery()
                        .eq(VerifyDevice::getStatus, status)
                        .orderByDesc(VerifyDevice::getCreatedAt));
    }

    /** 更新：返回受影响行数，0 表示目标记录不存在。 */
    public int updateStatus(Long id, String status) {
        VerifyDevice update = new VerifyDevice();
        update.setId(id);
        update.setStatus(status);
        update.setUpdatedAt(nowWithoutNanos());
        return mapper.updateById(update);
    }

    public int delete(Long id) {
        return mapper.deleteById(id);
    }

    public long count() {
        return mapper.selectCount(null);
    }

    /**
     * 统一时间戳精度：截到毫秒。
     *
     * <p>MySQL 的 DATETIME(3) 只存到毫秒，Java 的 LocalDateTime.now() 带纳秒，
     * 不截断就会出现“写进去和读出来差几百纳秒”的假失败，也会让 created_at 与 updated_at 比对失真。</p>
     */
    private static LocalDateTime nowWithoutNanos() {
        return LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
    }
}
