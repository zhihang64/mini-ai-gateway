package com.zhihang.aigateway.proxy;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhihang.aigateway.entity.ModelChannelEntity;
import com.zhihang.aigateway.mapper.ModelChannelMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 上游模型通道查询服务，命中复合索引 idx_model_priority (model_name, status, priority)。
 */
@Service
@RequiredArgsConstructor
public class ChannelLookupService {

    private final ModelChannelMapper modelChannelMapper;

    public List<ModelChannelEntity> findEnabledChannels(String modelName) {
        return modelChannelMapper.selectList(
                Wrappers.<ModelChannelEntity>lambdaQuery()
                        .eq(ModelChannelEntity::getModelName, modelName)
                        .eq(ModelChannelEntity::getStatus, "ENABLED")
                        .orderByAsc(ModelChannelEntity::getPriority, ModelChannelEntity::getId)
        );
    }
}
