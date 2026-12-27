package com.gzu.labfault.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 临时验证实体：对应 MySQL 中的 {@code t_it_verify_device}。
 *
 * <p>这**不是**正式业务表，只为打通“实体 → Mapper → Service → 数据库”这条链路。
 * 正式的设备、工单、知识文档等表要等 SRS 结构确定后再建，
 * 届时本类与 {@code VerifyDeviceMapper}、{@code VerifyDeviceService} 一并删除。</p>
 */
@TableName("t_it_verify_device")
public class VerifyDevice {

    /** 主键：由 MyBatis-Plus 雪花算法生成（assign_id），不依赖数据库自增。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String deviceCode;

    private String deviceName;

    /** 设备状态：NORMAL / FAULT / REPAIRING。 */
    private String status;

    private String remark;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getDeviceCode() {
        return deviceCode;
    }

    public void setDeviceCode(String deviceCode) {
        this.deviceCode = deviceCode;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public void setDeviceName(String deviceName) {
        this.deviceName = deviceName;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
