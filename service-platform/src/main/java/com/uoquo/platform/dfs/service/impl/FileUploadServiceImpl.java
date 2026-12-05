package com.uoquo.platform.dfs.service.impl;

import com.uoquo.platform.common.PlatformCacheKey;
import com.uoquo.platform.common.exception.PlatformReturnCode;
import com.uoquo.platform.dfs.model.dto.UploadConfigDto;
import com.uoquo.platform.dfs.model.dto.UploadFileDto;
import com.uoquo.platform.dfs.model.param.UploadConfigParam;
import com.uoquo.platform.dfs.model.param.UploadFileParam;
import com.uoquo.platform.dfs.model.param.UploadFinishBase64Param;
import com.uoquo.platform.dfs.model.pojo.UploadConfig;
import com.uoquo.platform.dfs.service.FileUploadService;
import com.uoquo.utils.*;
import com.uoquo.utils.crypto.MD5;
import com.uoquo.utils.json.JsonUtil;
import com.uoquo.web.exception.ForbiddenException;
import com.uoquo.web.exception.ParamEmtpyException;
import com.uoquo.web.exception.ParamErrorException;
import com.uoquo.web.exception.UoquoException;
import com.uoquo.utils.spring.RedisUtil;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 文件上传
 */
@Service
public class FileUploadServiceImpl implements FileUploadService {

	private static final Logger log = LoggerFactory.getLogger(FileUploadServiceImpl.class);

	/**
	 * 缓存过期时间（默认5小时）
	 * 18000s = 5 * 60 * 60
	 */
	@Value("${app.timeout.up-code:18000}")
	private Integer CACHE_TIMEOUT;

    /**
     * 静态资源前缀
     */
    @Value("${app.host.static:/}")
    private String staticHost;

	/**
	 * 临时上传目录
	 */
	@Value("${app.temp-dir}")
	private String tempDir;

	/**
	 * 文件存储目录
	 */
	@Value("${app.data-dir}")
	private String dataDir;

	/**
	 * 目录缓存的最大条数
	 */
	private static final int KNOWN_DIR_MAX = 10000;

	/**
	 * 本进程内已确认存在的目录（LRU，超过上限自动淘汰最久未使用的目录）。
	 * 写文件前只在首次遇到某个目录时执行创建，避免每次写入都发起目录创建或检查的元数据请求。
	 * 目录可能被清理任务或其他实例删除，因此写入失败（NoSuchFileException）时会移除缓存并重试。
	 */
	private final Map<Path, Boolean> knownDirs = Collections.synchronizedMap(new LinkedHashMap<Path, Boolean>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<Path, Boolean> eldest) {
			// 超过上限时淘汰最久未使用的目录
			return size() > KNOWN_DIR_MAX;
		}
	});

	/**
	 * 文件分块大小（默认5M）
	 */
	@Value("${app.dfs.chunk-size:5MB}")
	private DataSize chunkSize;

	@Override
	public UploadConfigDto getConfig(UploadConfigParam param) {
        // 生成上传码
        String code = IDGenerator.getNextULID();
		// 1. 计算分块信息
		long partLen = chunkSize.toBytes();
		long partTotal = (long)Math.ceil((double)param.getFileSize() / partLen);
		// 分块临时文件放在当天的日期子目录下，清理时只需要扫描过期的日期目录
		String tempSubDir = todayDir();
		List<Integer> list = this.checkTempFile(code, tempSubDir, partTotal);
		// 2. 将配置信息放入缓存
        String filePath = this.getFilePath(param.getFilePath(), param.getFileName());
        // 放入缓存
		UploadConfig config = new UploadConfig();
		config.setFileMd5(param.getFileMd5());
		config.setFileSize(param.getFileSize());
        config.setFileType(FileUtil.getSuffixByName(param.getFileName()));
        config.setFileName(param.getFileName());
		config.setFilePath(filePath);
		config.setChunkSize(partLen);
		config.setChunkTotal(partTotal);
		config.setBusinessId(param.getBusinessId());
		config.setTempSubDir(tempSubDir);
		RedisUtil.put(PlatformCacheKey.DFS_UPLOAD_PREFIX + code, config, CACHE_TIMEOUT);
		// 3. 返回信息
        UploadConfigDto dto = new UploadConfigDto();
		dto.setChunkList(list);
		dto.setChunkSize(partLen);
		dto.setUploadCode(code);
		log.info("read upload file. {code={}, path={}, md5={}, bid={}}", code, filePath, param.getFileMd5(), param.getBusinessId());
		return dto;
	}

	@Override
	public Integer uploadFileByChunk(String uploadCode, long chunkIndex, long chunkSize, InputStream input) throws IOException {
		// 1. 有效性检测
		UploadConfig config = RedisUtil.get(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, UploadConfig.class);
		if (config == null) {
			throw new UoquoException(PlatformReturnCode.FILE_UPLOAD_INVALID);
		} else if (config.getChunkTotal() < chunkIndex) {
			throw new ParamErrorException("chunkIndex");
		} else if (config.getChunkSize() < chunkSize) {
			throw new ParamErrorException("chunkSize");
		}
		// 2. 临时文件校验
		Path cfgFile = tempFile(config.getTempSubDir(), uploadCode, ".cfg");
		Path tmpFile = tempFile(config.getTempSubDir(), uploadCode, ".tmp");
		if (!Files.exists(tmpFile) || !Files.exists(cfgFile)) {
			// 如果有文件不存在，说明是非法请求
			throw new ForbiddenException();
		}
        // 为了限制多线程上传，导致存储暴涨，因此只能顺序上传，也就是当前写入的位置不能大于临时文件的大小
        long pos = chunkIndex * config.getChunkSize();
		if (Files.size(tmpFile) < pos) {
			throw new ParamErrorException("chunkIndex");
		}
		// 2.1 临时文件即将被改写，之前最后一块校验得到的 MD5 结果失效
		if (config.isMd5Checked()) {
			config.setMd5Checked(false);
			RedisUtil.put(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, config, CACHE_TIMEOUT);
		}
		// 3. 上传当前块数据
		try (
				FileChannel rafTmp = FileChannel.open(tmpFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
				FileChannel rafCfg = FileChannel.open(cfgFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
		) {
			// 3.1 将分块数据写入文件（一次读取1M）
			rafTmp.position(pos);
			long writeLen = 0;
			ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
			ReadableByteChannel inputChannel = Channels.newChannel(input);
			int len = -1;
			while((len = inputChannel.read(buffer)) != -1) {
				buffer.flip();
				while (buffer.hasRemaining()) {
					rafTmp.write(buffer);
				}
				buffer.clear();
				writeLen += len;
			}
			// 3.2 更新分块完成信息
			if (writeLen < chunkSize) {
				log.error("upload file chunk error. {code={}, chunk={}, size={}, writeSize={}, config={}}",
						uploadCode, chunkIndex, chunkSize, writeLen, JsonUtil.serialize(config));
				throw new UoquoException(PlatformReturnCode.FILE_SAVE_FAILED);
			}
			// 3.2 更新分块完成信息
			rafCfg.write(ByteBuffer.wrap(new byte[]{Byte.MAX_VALUE}), chunkIndex);
			log.debug("upload file chunk success. {code={}, chunk={}, size={}, config={}}", uploadCode, chunkIndex, chunkSize, JsonUtil.serialize(config));
		} catch (IOException e) {
			log.error("upload file chunk error. {code={}, chunk={}, size={}, config={}}", uploadCode, chunkIndex, chunkSize, JsonUtil.serialize(config), e);
			throw e;
		}
		// 4. 完成校验
		List<Integer> list = this.getUnfinishedChunks(uploadCode, config.getTempSubDir(), config.getChunkTotal());
		if (!list.isEmpty()) {
			return list.get(0);
		}
        // 5. 校验MD5（仅最后一包数据传完了才会触发）
        if (StringUtil.isNull(config.getFileMd5())) {
            log.debug("file md5 is not cache, skip check md5. {code={}, path={}, bid={}}", uploadCode, config.getFilePath(), config.getBusinessId());
            return null;
        }
		String md5 = MD5.encryptFile(tmpFile, config.getBusinessId());
		if (!config.getFileMd5().equalsIgnoreCase(md5)) {
            // 调试模式时不删除临时文件，方便对照排查
            if (log.isInfoEnabled()) {
                deleteFile(cfgFile);
                deleteFile(tmpFile);
            }
			RedisUtil.remove(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode);
			log.error("check file md5 error. {code={}, chunk={}, size={}, server_md5={}, config={}}", uploadCode, chunkIndex, chunkSize, md5, JsonUtil.serialize(config));
            throw new UoquoException(PlatformReturnCode.FILE_UPLOAD_BROKEN);
		}
		// 记录校验结果，完成接口可直接复用，不再对大文件重复计算 MD5
		config.setMd5Checked(true);
		RedisUtil.put(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, config, CACHE_TIMEOUT);
		log.info("check file md5 success. {code={}, chunk={}, size={}, config={}}", uploadCode, chunkIndex, chunkSize, JsonUtil.serialize(config));
		return null;
	}

	@Override
	public UploadFileDto finishByChunk(String filePath, String uploadCode) {
		// 1. 有效性校验
        UploadConfig config = RedisUtil.get(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, UploadConfig.class);
        RedisUtil.remove(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode);
        if (config == null) {
            throw new UoquoException(PlatformReturnCode.FILE_UPLOAD_INVALID);
        }
        try {
            checkTempFileMd5(uploadCode, config.getTempSubDir(), config.getBusinessId(), config.getFileMd5(), config.isMd5Checked());
        } catch (Exception e) {
            log.error("bid[{}] code[{}] check md5[{}] failed: {}", config.getBusinessId(), uploadCode, config.getFileMd5(), e.getMessage());
            throw e;
        }
        // 2. 迁移临时文件到存储路径
        String dstFilePath = StringUtil.notNull(filePath) ? filePath : config.getFilePath();
		Path cfgFile = tempFile(config.getTempSubDir(), uploadCode, ".cfg");
		Path tmpFile = tempFile(config.getTempSubDir(), uploadCode, ".tmp");
        Path dstFile = this.resolveDataPath(dstFilePath);
		try {
			moveFile(tmpFile, dstFile);
			log.debug("bid[{}] code[{}] move file [{}] to [{}].", config.getBusinessId(), uploadCode, tmpFile.toAbsolutePath().toString(), dstFile.toAbsolutePath().toString());
            // 调试模式时不删除临时文件，方便对照排查
            if (log.isInfoEnabled()) {
                deleteFile(cfgFile);
                deleteFile(tmpFile);
            }
			log.info("bid[{}] code[{}] move to [{}] success.", config.getBusinessId(), uploadCode, dstFile.toAbsolutePath().toString());
            UploadFileDto dto = new UploadFileDto();
            dto.setUploadCode(uploadCode);
            dto.setFileMd5(config.getFileMd5());
            dto.setFilePath(dstFilePath);
			return dto;
		} catch (Exception e) {
            log.info("bid[{}] code[{}] move to [{}] failed: {}", config.getBusinessId(), uploadCode, dstFile.toAbsolutePath().toString(), e.getMessage());
            throw new UoquoException(PlatformReturnCode.FILE_SAVE_FAILED);
		}
	}

    @Override
    public UploadFileDto uploadFileByBase64(UploadFileParam param) {
        // 没有文件名时，从 data:[^;]+;base64, 提取后缀名
        if (StringUtil.isNull(param.getFilePath()) && StringUtil.isNull(param.getFileName())) {
            String suffix = FileUtil.getSuffixByBase64(param.getFileContent());
            if (StringUtil.isNull(suffix)) {
                throw new ParamEmtpyException("文件名称不可以为空");
            }
            param.setFileName(IDGenerator.getNextULID() + "." + suffix);
        }
        // 1. 解码
        byte[] bytes ;
        try {
            String fileContent = param.getFileContent();
            // 去除WEB格式的类型头
            fileContent = fileContent.replaceAll("^data:(.)*;base64,", "");
            bytes = Base64.getDecoder().decode(fileContent);
        } catch (Exception e) {
            log.error("Base64解码失败：{}, data=\n{}", e.getMessage(), param.getFileContent());
            throw new UoquoException(PlatformReturnCode.FILE_SAVE_FAILED, e);
        }
        // 2. 最多允许上传2倍分块的大小
        long maxSize = chunkSize.toBytes() * 2;
        if (bytes.length > maxSize) {
            log.warn("允许的文件大小：{}, 待保存的大小：{}", maxSize, bytes.length);
            throw new UoquoException(PlatformReturnCode.FILE_TOO_BIG);
        }
        // 3. 保存
        String uploadCode = IDGenerator.getNextULID();
        UploadFileDto dto = new UploadFileDto();
        dto.setUploadCode(uploadCode);
        dto.setFileName(param.getFileName());
        dto.setFileSize((long) bytes.length);
        dto.setFileType(FileUtil.getSuffixByName(param.getFileName()));
        // 文件转存
        Path saveFile;
        String fileName = String.format("%s.%s", uploadCode, dto.getFileType());
        String filePath = this.getFilePath(param.getFilePath(), fileName);
        if ((param.getFinalFile() != null) && param.getFinalFile()) {
            // 最终存储
            saveFile = this.resolveDataPath(filePath);
            dto.setFilePath(filePath);
        } else {
            // 临时存储
            String tempPath = this.getFilePath("/", fileName);
            saveFile = Path.of(this.tempDir + tempPath);
            dto.setFilePath(String.format("/temp%s", tempPath));
        }
        boolean saveFlag = writeFile(saveFile, bytes);
        if (!saveFlag) {
            log.error("文件[{}]保存失败.", dto.getFilePath());
            throw new UoquoException(PlatformReturnCode.FILE_SAVE_FAILED);
        }
        // 4. TODO 计算文件MD5
//        dto.setFileMd5(MD5.encryptFile(saveFile, param.getBusinessId()));
        // 5. 放入缓存，用于删除或迁移文件
        UploadConfig config = new UploadConfig();
        config.setFilePath(filePath);
        config.setTempPath(dto.getFilePath().replaceAll("^/temp", ""));
        config.setFileName(dto.getFileName());
        config.setFileSize(dto.getFileSize());
        config.setFileType(dto.getFileType());
        config.setBusinessId(param.getBusinessId());
        RedisUtil.put(PlatformCacheKey.DFS_UPLOAD_PREFIX + dto.getUploadCode(), config, CACHE_TIMEOUT);
        // 6. 返回前端时拼接前缀（用于域名动静分离）
        dto.setShowPath(staticHost + dto.getFilePath());
        return dto;
    }

    @Override
    public UploadFileDto finishByBase64(String uploadCode, String filePath) throws IOException {
        // 1. 基本校验
        UploadConfig config = RedisUtil.get(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, UploadConfig.class);
        if (config == null) {
            // 当前上传码不存在时，尝试判断最终文件是否存在
            Path dstFile = null;
            if (StringUtil.notNull(filePath)) {
                dstFile = this.resolveDataPath(filePath);
            }
            if (dstFile == null || !Files.exists(dstFile) || Files.isDirectory(dstFile)) {
                throw new UoquoException(PlatformReturnCode.FILE_NOT_EXIST);
            }
            // 拼接返回对象
            UploadFileDto dto = new UploadFileDto();
            dto.setUploadCode(uploadCode);
//            dto.setFileMd5(config.getFileMd5());
            dto.setFileName(dstFile.getFileName().toString());
            dto.setFilePath(filePath);
            dto.setFileSize(Files.size(dstFile));
            dto.setFileType(FileUtil.getSuffixByName(dstFile.getFileName().toString()));
            return dto;
        }
        // 2. 迁移文件
        UploadFileDto dto = this.finishByBase64Move(uploadCode);
        // 3. 删除上传码
        RedisUtil.remove(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode);
        return dto;
    }

    @Override
    public List<UploadFileDto> finishByBase64(UploadFinishBase64Param param) throws IOException {
        List<UploadFileDto> result = new ArrayList<>();
        if (param.getZipEnable() != null && param.getZipEnable()) {
            // 1. 需要压缩
            // 压缩到临时文件
            String zipFilePath = IDGenerator.getNextULID() + ".zip";
            Path zipFile = Path.of(this.tempDir + "/" + zipFilePath);
            this.finishByBase64Zip(zipFile, param.getUploadCodes());
            // 迁移到最终文件
            Path dstFile = this.resolveDataPath(param.getFilePath());
            moveFile(zipFile, dstFile);
            UploadFileDto dto = new UploadFileDto();
            dto.setFilePath(param.getFilePath());
            result.add(dto);
        } else {
            // 2. 不需要压缩
            for (String uploadCode : param.getUploadCodes()) {
                result.add(this.finishByBase64Move(uploadCode));
            }
        }
        // 3. 删除缓存
        for (String uploadCode : param.getUploadCodes()) {
            UploadConfig config = RedisUtil.get(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, UploadConfig.class);
            if (config == null) {
                continue;
            }
            RedisUtil.remove(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode);
            Path tmpFile = Path.of(this.tempDir + "/" + config.getTempPath());
            deleteFile(tmpFile);
        }
        return result;
    }

    @Override
    public List<String> deleteFileByPath(List<String> pathList) {
        List<String> result = new ArrayList<>();
        for (String filePath : pathList) {
            if (StringUtil.isNull(filePath)) {
                continue;
            }
            try {
                Path file = this.resolveDataPath(filePath);
                Files.deleteIfExists(file);
                log.info("删除文件[{}]成功.", filePath);
            } catch (Exception e) {
                log.error("删除文件[{}]失败.", filePath, e);
                result.add(filePath);
            }
        }
        return result;
    }

    @Override
    public void clearTempFile(List<String> uploadCodes) {
        for (String uploadCode : uploadCodes) {
            try  {
                UploadConfig config = RedisUtil.get(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, UploadConfig.class);
                if (config == null) {
                    log.warn("上传缓存[{}]不存在.", uploadCode);
                    continue;
                }
                Path tmpFile = Path.of(this.tempDir + "/" + config.getTempPath());
                deleteFile(tmpFile);
                RedisUtil.remove(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode);
                log.debug("删除临时文件[{}]成功. {}", uploadCode, tmpFile.toAbsolutePath().toString());
            } catch (Exception e) {
                log.error("删除临时文件[{}]失败: {}", uploadCode, e.getMessage());
            }
        }
    }

    /**
     * 单文件迁移
     */
    private UploadFileDto finishByBase64Move(String uploadCode) {
        UploadConfig config = RedisUtil.get(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, UploadConfig.class);
        if (config == null) {
            log.warn("上传码[{}]不存在", uploadCode);
            throw new UoquoException(PlatformReturnCode.FILE_UPLOAD_INVALID, uploadCode);
        }
        Path tmpFile = Path.of(this.tempDir + "/" + config.getTempPath());
        Path dstFile = this.resolveDataPath(config.getFilePath());
        try {
            if (Files.exists(tmpFile)) {
                // 临时文件存在，则说明可以进行迁移
                moveFile(tmpFile, dstFile);
                log.info("bid[{}] code[{}] move to [{}] success.", config.getBusinessId(), uploadCode, dstFile.toAbsolutePath().toString());
            } else if (!Files.exists(dstFile)) {
                // 临时文件和目标文件都不存在，说明文件有损坏
                throw new UoquoException(PlatformReturnCode.FILE_UPLOAD_INVALID, uploadCode);
            } else {
                // 临时文件不存在，但目标文件存在，则说明已经迁移过了
            }
            UploadFileDto dto = new UploadFileDto();
            dto.setUploadCode(uploadCode);
            dto.setFileMd5(config.getFileMd5());
            dto.setFileName(config.getFileName());
            dto.setFilePath(config.getFilePath());
            dto.setFileSize(config.getFileSize());
            dto.setFileType(config.getFileType());
            return dto;
        } catch (Exception e) {
            log.info("bid[{}] code[{}] move to [{}] failed: {}", config.getBusinessId(), uploadCode, dstFile.toAbsolutePath().toString(), e.getMessage());
            throw new UoquoException(PlatformReturnCode.FILE_SAVE_FAILED);
        }
    }

    @Override
    public void clearTempFile() {
        // 目录可能被删除，清理前先丢弃目录缓存
        knownDirs.clear();
        long maxAge = 7 * 24 * 60 * 60 * 1000L;
        Path root = Path.of(this.tempDir);
        if (!Files.isDirectory(root)) {
            return;
        }
        // 超过7天的日期目录才需要逐个检查，最近的日期目录整体跳过，避免每次清理都遍历全部临时文件
        LocalDate expireBefore = LocalDate.now().minusDays(7);
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                if (isYearDir(child)) {
                    clearExpiredDayDirs(child, expireBefore, maxAge);
                } else {
                    // 旧版扁平布局的临时文件，按修改时间逐个清理
                    clearTempFile(child, maxAge);
                }
            }
        } catch (IOException e) {
            log.warn("遍历临时目录[{}]失败", root, e);
        }
    }

    /**
     * 清理年目录下已过期的日期目录（yyyy/MMdd）。无法识别日期的目录按过期处理，逐个检查.
     */
    private void clearExpiredDayDirs(Path yearDir, LocalDate expireBefore, long maxAge) {
        try (DirectoryStream<Path> days = Files.newDirectoryStream(yearDir)) {
            for (Path day : days) {
                LocalDate date = parseDayDir(yearDir, day);
                if (date == null || !date.isAfter(expireBefore)) {
                    clearTempFile(day, maxAge);
                }
            }
        } catch (IOException e) {
            log.warn("遍历临时目录[{}]失败", yearDir, e);
        }
    }

    /**
     * 判断是否为年目录（4 位数字）
     */
    private boolean isYearDir(Path path) {
        String name = path.getFileName().toString();
        return name.length() == 4 && name.chars().allMatch(Character::isDigit) && Files.isDirectory(path);
    }

    /**
     * 解析日期目录（年目录下的 MMdd）。无法解析时返回 null
     */
    private LocalDate parseDayDir(Path yearDir, Path day) {
        String year = yearDir.getFileName().toString();
        String md = day.getFileName().toString();
        if (md.length() != 4 || !md.chars().allMatch(Character::isDigit)) {
            return null;
        }
        try {
            return LocalDate.of(Integer.parseInt(year), Integer.parseInt(md.substring(0, 2)), Integer.parseInt(md.substring(2)));
        } catch (DateTimeException | NumberFormatException e) {
            return null;
        }
    }

    /**
     * 删除超过7天的文件，以及空目录
     */
    private void clearTempFile(Path file, long maxAge) {
        try {
            // 每个条目只获取一次属性，避免对同一文件重复发起元数据请求
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            if (attrs.isDirectory()) {
                boolean empty = true;
                try (DirectoryStream<Path> files = Files.newDirectoryStream(file)) {
                    for (Path child : files) {
                        empty = false;
                        clearTempFile(child, maxAge);
                    }
                }
                if (empty) {
                    Files.deleteIfExists(file);
                }
            } else {
                long lastModified = attrs.lastModifiedTime().toMillis();
                if (lastModified < System.currentTimeMillis() - maxAge) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            log.warn("清理临时文件[{}]失败", file, e);
        }
    }

	/**
	 * 校验临时文件的有效性
	 * @param md5Checked 最后一块上传完成时是否已校验通过（已校验则不再重复计算全量 MD5）
	 */
	private void checkTempFileMd5(String tempFileName, String tempSubDir, String businessId, String fileMd5, boolean md5Checked) {
		// 1. 有效性校验
		Path cfgFile = tempFile(tempSubDir, tempFileName, ".cfg");
		Path tmpFile = tempFile(tempSubDir, tempFileName, ".tmp");
		if (!Files.exists(tmpFile) || !Files.exists(cfgFile)) {
            throw new UoquoException(PlatformReturnCode.FILE_NOT_EXIST);
		}
		// 2. 已在最后一块上传完成时校验通过，且之后没有分块被重写，直接复用结果
		if (md5Checked) {
			log.debug("bid[{}] code[{}] md5 already checked, skip.", businessId, tempFileName);
			return;
		}
		// 3. 校验MD5（防止没有上传完，直接调用完成接口）
        if (StringUtil.isNull(fileMd5)) {
            log.warn("bid[{}] code[{}] not cache md5, skip check.", businessId, tempFileName);
            return;
        }
        String md5 = MD5.encryptFile(tmpFile, businessId);
        if (!fileMd5.equalsIgnoreCase(md5)) {
            // 调试模式时不删除临时文件，方便对照排查
            if (log.isInfoEnabled()) {
                deleteFile(cfgFile);
                deleteFile(tmpFile);
            }
            log.warn("bid[{}] code[{}] check md5 failed: cache_md5={}, server_md5={}", businessId, tempFileName, fileMd5, md5);
            throw new UoquoException(PlatformReturnCode.FILE_UPLOAD_BROKEN);
        }
        log.info("bid[{}] code[{}] check md5 success.", businessId, tempFileName);
	}

	/**
	 * 检查临时文件.
	 * <ul>
	 *   <li>1. 文件不存在，创建空文件.</li>
	 *   <li>2. 文件存在，返回未完成的块.</li>
	 * </ul>
	 */
	private List<Integer> checkTempFile(String uploadCode, String tempSubDir, long partTotal) {
		// 1. 临时文件及其分片信息
		Path cfgFile = tempFile(tempSubDir, uploadCode, ".cfg");
		Path tmpFile = tempFile(tempSubDir, uploadCode, ".tmp");
		try {
            ensureDirectory(cfgFile.getParent());
        } catch (IOException e) {
            log.warn("create directory [{}] error.", cfgFile.getParent(), e);
            return this.getUnfinishedChunks(uploadCode, tempSubDir, partTotal);
        }
		// 如果两个文件都存在，说明之前上传过，直接续传
		// 如果有任一一个不存在，则说明是损坏文件，此时删除，重新创建
		if (Files.exists(cfgFile) && Files.exists(tmpFile)) {
			return this.getUnfinishedChunks(uploadCode, tempSubDir, partTotal);
		}
        if (Files.exists(cfgFile)) {
			deleteFile(cfgFile);
		}
        if (Files.exists(tmpFile)) {
			deleteFile(tmpFile);
		}
		// 2. 创建空白文件
		try (
				FileChannel channel = FileChannel.open(cfgFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
		) {
            // 创建空白分片信息文件
			if (partTotal > 0) {
                channel.position(partTotal - 1);
                channel.write(ByteBuffer.wrap(new byte[]{0}));
            }
            // 创建空白临时文件
			Files.createFile(tmpFile);
		} catch (IOException e) {
			log.warn("create blank file [{}] error.", cfgFile.toAbsolutePath().toString(), e);
		}
        // 直接创建空白文件，避免一次性预分配完整文件产生额外磁盘占用
		return this.getUnfinishedChunks(uploadCode, tempSubDir, partTotal);
	}

	/**
	 * 获取未上传的文件块.<br>
	 * 分块状态文件只有 partTotal 字节，一次性读取后在内存中判断，避免逐字节读取产生大量 NFS 请求。
	 * 读取失败时视为全部未完成，避免误判为已上传完成。
	 */
	private List<Integer> getUnfinishedChunks(String uploadCode, String tempSubDir, long partTotal) {
		List<Integer> list = new ArrayList<>();
		Path cfgFile = tempFile(tempSubDir, uploadCode, ".cfg");
		try {
			byte[] status = Files.readAllBytes(cfgFile);
			for (int i = 0; i < partTotal; i++) {
				if (i >= status.length || status[i] != Byte.MAX_VALUE) {
					list.add(i);
				}
			}
		} catch (IOException e) {
			log.warn("read file [{}] error.", cfgFile.toAbsolutePath().toString(), e);
			list.clear();
			for (int i = 0; i < partTotal; i++) {
				list.add(i);
			}
		}
		return list;
	}

    /**
     * 分块临时文件路径（不含扩展名时的基础路径为 临时目录[/日期子目录]/上传码）.<br>
     * tempSubDir 为空时使用旧版扁平布局，兼容升级前已经开始的上传.
     */
    private Path tempFile(String tempSubDir, String uploadCode, String extension) {
        Path dir = (tempSubDir == null) ? Path.of(this.tempDir) : Path.of(this.tempDir, tempSubDir);
        return dir.resolve(uploadCode + extension);
    }

    /**
     * 当天的日期子目录，格式 yyyy/MMdd，与文件存储路径的日期格式一致
     */
    private String todayDir() {
        LocalDate today = LocalDate.now();
        return String.format("%04d/%02d%02d", today.getYear(), today.getMonthValue(), today.getDayOfMonth());
    }

    private Path resolveDataPath(String filePath) {
        String relativePath = filePath.replace('\\', '/');
        while (relativePath.startsWith("/")) {
            relativePath = relativePath.substring(1);
        }
        Path root = Path.of(this.dataDir).toAbsolutePath().normalize();
        Path candidate = root.resolve(relativePath).normalize();
        if (!candidate.startsWith(root)) {
            throw new ParamErrorException("filePath");
        }
        return candidate;
    }

    /**
     * 确保目录存在。已确认存在的目录直接跳过，不再发起元数据请求.
     */
    private void ensureDirectory(Path dir) throws IOException {
        if (knownDirs.get(dir) != null) {
            return;
        }
        Files.createDirectories(dir);
        knownDirs.put(dir, Boolean.TRUE);
    }

    /**
     * 在父目录存在的前提下执行文件操作.<br>
     * 父目录已缓存时直接操作；若操作时发现目录已被清理（{@link NoSuchFileException}），移除缓存后重建目录并重试一次。
     */
    private <T> T withParentDir(Path file, IoAction<T> action) throws IOException {
        Path parent = file.getParent();
        if (parent == null) {
            return action.run();
        }
        if (knownDirs.get(parent) != null) {
            try {
                return action.run();
            } catch (NoSuchFileException e) {
                knownDirs.remove(parent);
            }
        }
        Files.createDirectories(parent);
        knownDirs.put(parent, Boolean.TRUE);
        return action.run();
    }

    @FunctionalInterface
    private interface IoAction<T> {
        T run() throws IOException;
    }

    private void deleteFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("删除文件[{}]失败", file, e);
        }
    }

    private void moveFile(Path source, Path target) throws IOException {
        withParentDir(target, () -> Files.move(source, target, StandardCopyOption.REPLACE_EXISTING));
    }

    private boolean writeFile(Path file, byte[] bytes) {
        try {
            withParentDir(file, () -> Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING));
            return true;
        } catch (IOException e) {
            log.error("写入文件[{}]失败", file, e);
            return false;
        }
    }

    /**
     * 获取文件保存路径
     */
    private String getFilePath(String filePath, String fileName) {
        // 若指定了文件路径，则使用指定的路径
        if (StringUtil.notNull(filePath)) {
            if (filePath.endsWith("/")) {
                return filePath + fileName;
            } else {
                return filePath;
            }
        }
        // 按自定义规则拼接文件路径
        return String.format("/%s/%s", DateUtil.toString(new Date(), "yyyy/MMdd"), fileName);
    }

    /**
     * 批量压缩
     */
    private void finishByBase64Zip(Path zipFile, List<String> uploadCodes) throws IOException {
        try (ZipOutputStream zipOut = new ZipOutputStream(Files.newOutputStream(zipFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)))
        {
            for (String uploadCode : uploadCodes) {
                UploadConfig config = RedisUtil.get(PlatformCacheKey.DFS_UPLOAD_PREFIX + uploadCode, UploadConfig.class);
                if (config == null) {
                    log.warn("上传码[{}]不存在", uploadCode);
                    throw new UoquoException(PlatformReturnCode.FILE_UPLOAD_INVALID, uploadCode);
                }
                // 压缩文件
                zipOut.putNextEntry(new ZipEntry(config.getFilePath()));
                Path tmpFile = Path.of(this.tempDir + "/" + config.getTempPath());
                Files.copy(tmpFile, zipOut);
                zipOut.closeEntry();
                log.info("上传[{}]的文件[{}]放入临时压缩包[{}]的[{}]完成.", uploadCode, tmpFile.toAbsolutePath().toString(), zipFile.toAbsolutePath().toString(), config.getFilePath());
            }
        } catch (Exception e) {
            deleteFile(zipFile);
            throw e;
        }
    }
}
