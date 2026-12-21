package com.eda.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.eda.persistence.entity.SnapshotEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface SnapshotMapper extends BaseMapper<SnapshotEntity> {}
