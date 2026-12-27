package com.gzu.labfault.mapper;

import org.apache.ibatis.annotations.Mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.gzu.labfault.entity.VerifyDevice;

/**
 * 临时验证用 Mapper：只操作 MySQL 业务库的 {@code t_it_verify_device}。
 *
 * <p>{@code @Mapper} 注解让 MyBatis-Plus 自动配置扫描到它，无需在主类上加 @MapperScan。
 * 该 Mapper 绑定的是容器中 @Primary 的 businessDataSource，也就是 MySQL，
 * 不会误连 PostgreSQL 向量库。</p>
 */
@Mapper
public interface VerifyDeviceMapper extends BaseMapper<VerifyDevice> {
}
