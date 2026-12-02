use std::{
    fs::{self, File},
    io::{self, BufRead, BufReader, Read, Write},
    path::{Path, PathBuf},
};

use ana_protocol::UploadPartSpec;
use thiserror::Error;

pub const MAX_PART_BYTES: usize = 64 * 1024 * 1024;
pub const MAX_CONTENT_PARTS: usize = 4096;
const STREAM_BUFFER_BYTES: usize = 256 * 1024;

#[derive(Debug, Error)]
pub enum ContentError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("part size must be between 1 byte and 64 MiB")]
    InvalidPartSize,
    #[error("content exceeds the 4096-part budget")]
    TooManyParts,
}

#[derive(Debug, Clone)]
pub struct PreparedPart {
    pub spec: UploadPartSpec,
    pub path: PathBuf,
}

#[derive(Debug, Clone)]
pub struct PreparedContent {
    pub content_size: u64,
    pub content_blake3: String,
    pub parts: Vec<PreparedPart>,
}

/// Check a downloaded object before it is published to the device gallery.
/// A size or digest mismatch is ordinary invalid content, not an I/O failure.
pub fn verify_file_blake3(
    source: &Path,
    expected_size: u64,
    expected_blake3: &str,
) -> Result<bool, ContentError> {
    let mut input = File::open(source)?;
    let mut hasher = blake3::Hasher::new();
    let mut size = 0_u64;
    // Swift concurrency workers have small stacks; allocate the I/O buffer
    // directly on the heap when this verifier is called through the FFI.
    let mut buffer = vec![0_u8; 1024 * 1024];
    loop {
        let read = input.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        if read as u64 > expected_size - size {
            return Ok(false);
        }
        hasher.update(&buffer[..read]);
        size += read as u64;
    }
    Ok(size == expected_size && hasher.finalize().to_hex().as_str() == expected_blake3)
}

/// Split an original media file into resumable plaintext parts.
///
/// Confidentiality in transit is provided by the deployment's HTTPS or VPN. The
/// bytes written here and reconstructed by the server are intentionally the
/// original media bytes so server-side browsing and processing remain possible.
pub fn prepare_file(
    source: &Path,
    output_dir: &Path,
    part_size: usize,
) -> Result<PreparedContent, ContentError> {
    if part_size == 0 || part_size > MAX_PART_BYTES {
        return Err(ContentError::InvalidPartSize);
    }
    let reader = File::open(source)?;
    let source_size = reader.metadata()?.len();
    prepare_reader(reader, source_size, output_dir, part_size)
}

fn prepare_reader(
    reader: impl Read,
    source_size: u64,
    output_dir: &Path,
    part_size: usize,
) -> Result<PreparedContent, ContentError> {
    if source_size.div_ceil(part_size as u64).max(1) > MAX_CONTENT_PARTS as u64 {
        return Err(ContentError::TooManyParts);
    }
    fs::create_dir_all(output_dir)?;
    let hinted_capacity = source_size
        .saturating_add(1)
        .clamp(8 * 1024, STREAM_BUFFER_BYTES as u64) as usize;
    let mut reader = BufReader::with_capacity(part_size.min(hinted_capacity), reader);
    let mut content_hasher = blake3::Hasher::new();
    let mut content_size = 0_u64;
    let mut parts = Vec::new();

    for index in 0.. {
        // Keep the required first part for empty content, but avoid a trailing empty part.
        let empty = reader.fill_buf()?.is_empty();
        if empty && index > 0 {
            break;
        }
        if parts.len() == MAX_CONTENT_PARTS {
            return Err(ContentError::TooManyParts);
        }
        let mut filled = 0_usize;
        let mut part_hasher = blake3::Hasher::new();
        parts
            .try_reserve(1)
            .map_err(|_| io::Error::other("part metadata allocation refused"))?;
        let path = output_dir.join(format!("{index:08}.part"));
        let mut output = tempfile::NamedTempFile::new_in(output_dir)?;
        while !empty && filled < part_size {
            let buffer = reader.fill_buf()?;
            let count = buffer.len().min(part_size - filled);
            if count == 0 {
                break;
            }
            let bytes = &buffer[..count];
            output.write_all(bytes)?;
            content_hasher.update(bytes);
            if index > 0 {
                part_hasher.update(bytes);
            }
            reader.consume(count);
            filled += count;
        }
        output.as_file().sync_all()?;
        // Keep previous parts intact if reading or writing this replacement fails.
        output.persist(&path).map_err(|error| error.error)?;
        content_size += filled as u64;
        // At the first boundary the whole-content hasher also describes this part.
        let part_hash = if index == 0 {
            content_hasher.finalize()
        } else {
            part_hasher.finalize()
        };
        parts.push(PreparedPart {
            spec: UploadPartSpec {
                index,
                size: filled as u64,
                blake3: part_hash.to_hex().to_string(),
            },
            path,
        });
        if filled < part_size {
            break;
        }
    }

    Ok(PreparedContent {
        content_size,
        content_blake3: content_hasher.finalize().to_hex().to_string(),
        parts,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preparation_budgets_fail_before_creating_output() {
        let root = tempfile::tempdir().unwrap();
        let source = root.path().join("source");
        let output = root.path().join("parts");
        for size in [0, MAX_PART_BYTES + 1, usize::MAX] {
            assert!(matches!(
                prepare_file(&source, &output, size),
                Err(ContentError::InvalidPartSize)
            ));
            assert!(!output.exists());
        }
        fs::write(&source, vec![1; MAX_CONTENT_PARTS + 1]).unwrap();
        assert!(matches!(
            prepare_file(&source, &output, 1),
            Err(ContentError::TooManyParts)
        ));
        assert!(!output.exists());
    }

    fn check_parts(prepared: &PreparedContent, bytes: &[u8], part_size: usize) -> Vec<u8> {
        assert_eq!(prepared.content_size, bytes.len() as u64);
        assert_eq!(
            prepared.content_blake3,
            blake3::hash(bytes).to_hex().as_str()
        );
        assert_eq!(prepared.parts.len(), bytes.len().div_ceil(part_size).max(1));
        let mut original_parts = bytes.chunks(part_size);
        let mut restored = Vec::with_capacity(bytes.len());
        for (index, part) in prepared.parts.iter().enumerate() {
            let data = fs::read(&part.path).unwrap();
            assert_eq!(part.spec.index as usize, index);
            assert_eq!(part.spec.size, data.len() as u64);
            assert_eq!(part.spec.blake3, blake3::hash(&data).to_hex().as_str());
            assert_eq!(data, original_parts.next().unwrap_or_default());
            restored.extend_from_slice(&data);
        }
        restored
    }

    #[test]
    fn reconstructed_plaintext_parts_match_the_original() {
        let root = tempfile::tempdir().unwrap();
        let source = root.path().join("source");
        let parts_dir = root.path().join("parts");
        let downloaded = root.path().join("downloaded");
        let part_size = 2048;
        let fixture: Vec<_> = (0_u8..=250).cycle().take(2 * part_size + 1).collect();
        for size in [0, 1, part_size - 1, part_size, part_size + 1, fixture.len()] {
            let bytes = &fixture[..size];
            fs::write(&source, bytes).unwrap();
            let prepared = prepare_file(&source, &parts_dir, part_size).unwrap();
            fs::write(&downloaded, check_parts(&prepared, bytes, part_size)).unwrap();
            assert!(verify_file_blake3(
                &downloaded,
                prepared.content_size,
                &prepared.content_blake3
            )
            .unwrap());
            assert_eq!(fs::read(&downloaded).unwrap(), bytes);
        }
    }

    #[test]
    fn inexact_source_size_preserves_part_boundaries() {
        let root = tempfile::tempdir().unwrap();
        let bytes = b"first!!!second!!end";
        let part_size = 8;
        for hint in [0, 3, 64] {
            let prepared = prepare_reader(
                io::Cursor::new(bytes),
                hint,
                &root.path().join(hint.to_string()),
                part_size,
            )
            .unwrap();
            assert_eq!(check_parts(&prepared, bytes, part_size), bytes);
        }
    }

    #[test]
    fn multipart_preparation_caps_the_read_buffer_on_short_reads() {
        struct ShortReads<'a>(&'a [u8]);
        impl Read for ShortReads<'_> {
            fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
                assert!(buffer.len() <= STREAM_BUFFER_BYTES);
                let count = buffer.len().min(63 * 1024);
                self.0.read(&mut buffer[..count])
            }
        }

        let root = tempfile::tempdir().unwrap();
        let part_size = 2 * STREAM_BUFFER_BYTES + 17;
        let bytes: Vec<_> = (0_u8..=250).cycle().take(2 * part_size + 1).collect();
        let prepared = prepare_reader(
            ShortReads(&bytes),
            bytes.len() as u64,
            root.path(),
            part_size,
        )
        .unwrap();
        assert_eq!(check_parts(&prepared, &bytes, part_size), bytes);
    }

    #[test]
    fn failed_read_preserves_the_previous_part_and_cleans_the_temporary_file() {
        let root = tempfile::tempdir().unwrap();
        let existing = root.path().join("00000000.part");
        fs::write(&existing, b"previous part").unwrap();
        let failing = (&b"partial"[..]).chain(FailedRead);
        assert!(matches!(
            prepare_reader(failing, 12, root.path(), 12),
            Err(ContentError::Io(_))
        ));
        assert_eq!(fs::read(&existing).unwrap(), b"previous part");
        assert_eq!(fs::read_dir(root.path()).unwrap().count(), 1);
    }

    struct FailedRead;
    impl Read for FailedRead {
        fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
            Err(io::Error::other("test source failed"))
        }
    }

    #[test]
    fn downloaded_file_verification_checks_bytes_as_well_as_length() {
        let root = tempfile::tempdir().unwrap();
        let downloaded = root.path().join("downloaded");
        fs::write(&downloaded, b"expected").unwrap();
        let hash = blake3::hash(b"expected").to_hex().to_string();
        assert!(verify_file_blake3(&downloaded, 8, &hash).unwrap());
        fs::write(&downloaded, b"modified").unwrap();
        assert!(!verify_file_blake3(&downloaded, 8, &hash).unwrap());
        assert!(!verify_file_blake3(&downloaded, 7, &hash).unwrap());
        fs::remove_file(&downloaded).unwrap();
        assert!(matches!(
            verify_file_blake3(&downloaded, 8, &hash),
            Err(ContentError::Io(_))
        ));
    }

    #[test]
    fn downloaded_file_verification_runs_on_a_small_stack() {
        let root = tempfile::tempdir().unwrap();
        let downloaded = root.path().join("downloaded");
        let bytes = b"downloaded media";
        fs::write(&downloaded, bytes).unwrap();
        let source = downloaded.clone();
        let hash = blake3::hash(bytes).to_hex().to_string();
        let verified = std::thread::Builder::new()
            .stack_size(256 * 1024)
            .spawn(move || verify_file_blake3(&source, bytes.len() as u64, &hash))
            .unwrap()
            .join()
            .unwrap()
            .unwrap();
        assert!(verified);
    }
}
