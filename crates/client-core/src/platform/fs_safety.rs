//! Descriptor-relative checks for mobile staging and the SQLite parent directory.

#[cfg(not(target_vendor = "apple"))]
use rustix::fs::open;
use rustix::{
    fs::{fstat, mkdirat, openat, statat, unlinkat, AtFlags, Dir, FileType, Mode, OFlags},
    process::geteuid,
};
use std::{
    fs::File,
    io,
    path::{Component, Path, PathBuf},
};

const DIRECTORY_FLAGS: OFlags = OFlags::RDONLY
    .union(OFlags::DIRECTORY)
    .union(OFlags::NOFOLLOW)
    .union(OFlags::CLOEXEC);

// Ancestors require search permission, not directory-listing permission. Android
// sandboxes commonly allow only search on shared ancestors such as /data.
#[cfg(any(target_os = "linux", target_os = "android"))]
const WALK_FLAGS: OFlags = OFlags::PATH
    .union(OFlags::DIRECTORY)
    .union(OFlags::NOFOLLOW)
    .union(OFlags::CLOEXEC);
#[cfg(not(any(target_os = "linux", target_os = "android", target_vendor = "apple")))]
const WALK_FLAGS: OFlags = DIRECTORY_FLAGS;

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct RelativePath(PathBuf);

impl RelativePath {
    pub(crate) fn new(path: impl AsRef<Path>) -> Result<Self, Error> {
        let path = path.as_ref();
        if path.as_os_str().is_empty()
            || path.as_os_str().as_encoded_bytes().contains(&0)
            || path
                .components()
                .any(|part| !matches!(part, Component::Normal(_)))
        {
            return Err(Error::UnsafeRelativePath(path.to_path_buf()));
        }
        let canonical: PathBuf = path.components().collect();
        if canonical.as_os_str() != path.as_os_str() {
            return Err(Error::UnsafeRelativePath(path.to_path_buf()));
        }
        Ok(Self(path.to_path_buf()))
    }
    pub(crate) fn as_path(&self) -> &Path {
        &self.0
    }
}

#[derive(Debug)]
pub(crate) struct PrivateDirectory {
    path: PathBuf,
    directory: File,
}

impl PrivateDirectory {
    pub(crate) fn create(path: impl AsRef<Path>) -> Result<Self, Error> {
        let path = path.as_ref();
        if !path.is_absolute() {
            return Err(Error::AbsolutePathRequired(path.to_path_buf()));
        }
        let parent = path
            .parent()
            .ok_or_else(|| Error::UnsafeRelativePath(path.to_path_buf()))?;
        let name = path
            .file_name()
            .ok_or_else(|| Error::UnsafeRelativePath(path.to_path_buf()))?;
        let parent = open_directory(parent)?;
        let created = match mkdirat(&parent, name, Mode::from_raw_mode(0o700)) {
            Ok(()) => true,
            Err(rustix::io::Errno::EXIST) => false,
            Err(error) => return Err(io::Error::from(error).into()),
        };
        let directory = File::from(
            openat(&parent, name, DIRECTORY_FLAGS, Mode::empty()).map_err(io::Error::from)?,
        );
        let stat = fstat(&directory).map_err(io::Error::from)?;
        if stat.st_uid != geteuid().as_raw() || stat.st_mode & 0o7777 != 0o700 {
            return Err(Error::UnsafePermissions(path.to_path_buf()));
        }
        // Do not change the permissions of an existing path or symlink target.
        if created {
            directory.sync_all()?;
            parent.sync_all()?;
        }
        Ok(Self {
            path: path.to_path_buf(),
            directory,
        })
    }

    pub(crate) fn path(&self) -> &Path {
        &self.path
    }

    pub(crate) fn resolve(&self, relative: &RelativePath) -> PathBuf {
        self.path.join(relative.as_path())
    }

    pub(crate) fn sync(&self) -> Result<(), Error> {
        self.directory.sync_all()?;
        Ok(())
    }
}

// Darwin can reject all symlinks in one kernel lookup. Opening each ancestor
// separately asks an iOS sandbox for permissions outside its app container.
#[cfg(target_vendor = "apple")]
fn open_directory(path: &Path) -> Result<File, Error> {
    use std::os::unix::fs::OpenOptionsExt;
    if !path.is_absolute() {
        return Err(Error::AbsolutePathRequired(path.to_path_buf()));
    }
    if path
        .components()
        .any(|c| !matches!(c, Component::RootDir | Component::Normal(_)))
    {
        return Err(Error::UnsafeRelativePath(path.to_path_buf()));
    }
    Ok(std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW_ANY | libc::O_CLOEXEC)
        .open(path)?)
}

#[cfg(not(target_vendor = "apple"))]
fn open_directory(path: &Path) -> Result<File, Error> {
    if !path.is_absolute() {
        return Err(Error::AbsolutePathRequired(path.to_path_buf()));
    }
    let mut fd = open("/", WALK_FLAGS, Mode::empty()).map_err(io::Error::from)?;
    for component in path.components() {
        match component {
            Component::RootDir => (),
            Component::Normal(name) => {
                fd = openat(&fd, name, WALK_FLAGS, Mode::empty()).map_err(io::Error::from)?;
            }
            _ => return Err(Error::UnsafeRelativePath(path.to_path_buf())),
        }
    }
    // Return a readable handle anchored to the verified final directory, so
    // fsync and inventory retain their original behavior. No pathname rewalk.
    #[cfg(any(target_os = "linux", target_os = "android"))]
    let fd = openat(&fd, ".", DIRECTORY_FLAGS, Mode::empty()).map_err(io::Error::from)?;
    Ok(File::from(fd))
}

pub(crate) fn sync_file_and_parent(path: &Path) -> Result<(), Error> {
    let parent = path
        .parent()
        .ok_or_else(|| Error::UnsafeRelativePath(path.to_path_buf()))?;
    let name = path
        .file_name()
        .ok_or_else(|| Error::UnsafeRelativePath(path.to_path_buf()))?;
    let directory = open_directory(parent)?;
    let file = File::from(
        openat(
            &directory,
            name,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
            Mode::empty(),
        )
        .map_err(io::Error::from)?,
    );
    require_regular_single_link(&file, path)?;
    file.sync_all()?;
    directory.sync_all()?;
    Ok(())
}

fn require_regular_single_link(file: &File, path: &Path) -> Result<(), Error> {
    let stat = fstat(file).map_err(io::Error::from)?;
    if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
        return Err(Error::UnsafeFileType(path.to_path_buf()));
    }
    if stat.st_nlink != 1 {
        return Err(Error::MultipleLinks(path.to_path_buf()));
    }
    Ok(())
}

pub(crate) fn validate_directory_path(path: &Path) -> Result<(), Error> {
    open_directory(path).map(|_| ())
}

pub(crate) fn sync_directory(path: &Path) -> Result<(), Error> {
    open_directory(path)?.sync_all()?;
    Ok(())
}

pub(crate) fn remove_staged_parts(
    root: &Path,
    job: &str,
    generation: &str,
    indices: impl IntoIterator<Item = u32>,
) -> Result<(), Error> {
    use rustix::io::Errno;

    let root_fd = match open_directory(root) {
        Ok(fd) => fd,
        Err(Error::Io(error)) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(error),
    };
    let stat = fstat(&root_fd).map_err(io::Error::from)?;
    if stat.st_uid != geteuid().as_raw() || stat.st_mode & 0o7777 != 0o700 {
        return Err(Error::UnsafePermissions(root.to_path_buf()));
    }
    let job_fd = match openat(&root_fd, job, DIRECTORY_FLAGS, Mode::empty()) {
        Ok(fd) => File::from(fd),
        Err(Errno::NOENT) => return Ok(()),
        Err(error) => return Err(io::Error::from(error).into()),
    };
    let directory = match openat(&job_fd, generation, DIRECTORY_FLAGS, Mode::empty()) {
        Ok(fd) => File::from(fd),
        Err(Errno::NOENT) => return Ok(()),
        Err(error) => return Err(io::Error::from(error).into()),
    };
    for index in indices {
        let name = format!("{index:08}.part");
        let stat = match statat(&directory, name.as_str(), AtFlags::SYMLINK_NOFOLLOW) {
            Ok(stat) => stat,
            Err(Errno::NOENT) => continue,
            Err(error) => return Err(io::Error::from(error).into()),
        };
        let path = || root.join(job).join(generation).join(&name);
        if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
            return Err(Error::UnsafeFileType(path()));
        }
        if stat.st_nlink != 1 {
            return Err(Error::MultipleLinks(path()));
        }
        match unlinkat(&directory, name.as_str(), AtFlags::empty()) {
            Ok(()) | Err(Errno::NOENT) => (),
            Err(error) => return Err(io::Error::from(error).into()),
        }
    }
    directory.sync_all()?;
    match unlinkat(&job_fd, generation, AtFlags::REMOVEDIR) {
        Ok(()) => job_fd.sync_all()?,
        Err(Errno::NOENT | Errno::NOTEMPTY | Errno::EXIST) => (),
        Err(error) => return Err(io::Error::from(error).into()),
    }
    Ok(())
}

#[derive(Clone, Copy)]
pub(crate) struct InventoryLimits {
    pub(crate) max_entries: usize,
    pub(crate) max_total_bytes: u64,
}

pub(crate) fn bounded_directory_inventory(
    path: &Path,
    limits: InventoryLimits,
) -> Result<(), Error> {
    let root = open_directory(path)?;
    let mut stack = vec![Dir::new(root).map_err(io::Error::from)?];
    let mut entries = 0usize;
    let mut total_bytes = 0u64;
    while let Some(current) = stack.last_mut() {
        let Some(entry) = current.read() else {
            stack.pop();
            continue;
        };
        let entry = entry.map_err(io::Error::from)?;
        let name = entry.file_name();
        if matches!(name.to_bytes(), b"." | b"..") {
            continue;
        }
        entries = entries.checked_add(1).ok_or(Error::BudgetExceeded)?;
        if entries > limits.max_entries {
            return Err(Error::BudgetExceeded);
        }
        let parent = current.fd().map_err(io::Error::from)?;
        let stat = statat(parent, name, AtFlags::SYMLINK_NOFOLLOW).map_err(io::Error::from)?;
        let kind = FileType::from_raw_mode(stat.st_mode);
        if !matches!(kind, FileType::Directory | FileType::RegularFile) {
            return Err(Error::UnsafeFileType(
                name.to_string_lossy().into_owned().into(),
            ));
        }
        let fd = openat(
            parent,
            name,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
            Mode::empty(),
        )
        .map_err(io::Error::from)?;
        let opened = fstat(&fd).map_err(io::Error::from)?;
        if (opened.st_dev, opened.st_ino, opened.st_mode)
            != (stat.st_dev, stat.st_ino, stat.st_mode)
        {
            return Err(Error::IdentityChanged(
                name.to_string_lossy().into_owned().into(),
            ));
        }
        if kind == FileType::RegularFile && opened.st_nlink != 1 {
            return Err(Error::MultipleLinks(
                name.to_string_lossy().into_owned().into(),
            ));
        }
        total_bytes = total_bytes
            .checked_add(u64::try_from(opened.st_size).map_err(|_| Error::BudgetExceeded)?)
            .ok_or(Error::BudgetExceeded)?;
        if total_bytes > limits.max_total_bytes {
            return Err(Error::BudgetExceeded);
        }
        if kind == FileType::Directory {
            if stack.len() >= 128 {
                return Err(Error::BudgetExceeded);
            }
            stack.push(Dir::new(fd).map_err(io::Error::from)?);
        }
    }
    Ok(())
}

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("an absolute path is required: {0:?}")]
    AbsolutePathRequired(PathBuf),
    #[error("unsafe relative path: {0:?}")]
    UnsafeRelativePath(PathBuf),
    #[error("path is not a regular unlinked object: {0:?}")]
    UnsafeFileType(PathBuf),
    #[error("path has multiple links: {0:?}")]
    MultipleLinks(PathBuf),
    #[error("path is not privately owned with exact permissions: {0:?}")]
    UnsafePermissions(PathBuf),
    #[error("directory entry identity changed: {0:?}")]
    IdentityChanged(PathBuf),
    #[error("directory inventory budget exceeded")]
    BudgetExceeded,
    #[error(transparent)]
    Io(#[from] io::Error),
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        fs,
        os::unix::fs::{symlink, PermissionsExt},
    };

    #[test]
    fn rejecting_private_directory_does_not_repair_existing_permissions() {
        let temporary = tempfile::tempdir().unwrap();
        let root = temporary.path().canonicalize().unwrap();
        let existing = root.join("existing");
        fs::create_dir(&existing).unwrap();
        fs::set_permissions(&existing, fs::Permissions::from_mode(0o755)).unwrap();
        let link = root.join("link");
        symlink(&existing, &link).unwrap();

        assert!(PrivateDirectory::create(&link).is_err());
        assert!(matches!(
            PrivateDirectory::create(&existing),
            Err(Error::UnsafePermissions(_))
        ));
        assert_eq!(
            fs::metadata(&existing).unwrap().permissions().mode() & 0o7777,
            0o755
        );
        assert!(PrivateDirectory::create(link.join("nested")).is_err());
        assert!(!existing.join("nested").exists());
    }

    #[test]
    fn inventory_rejects_links_and_excessive_depth() {
        let temporary = tempfile::tempdir().unwrap();
        let base = temporary.path().canonicalize().unwrap();
        let root = base.join("root");
        fs::create_dir(&root).unwrap();
        let alias = base.join("alias");
        symlink(&root, &alias).unwrap();
        let limits = InventoryLimits {
            max_entries: 1000,
            max_total_bytes: 16 * 1024 * 1024,
        };
        assert!(bounded_directory_inventory(&alias, limits).is_err());

        let mut parent = root.clone();
        for _ in 0..128 {
            parent = parent.join("d");
            fs::create_dir(&parent).unwrap();
        }
        assert!(matches!(
            bounded_directory_inventory(&root, limits),
            Err(Error::BudgetExceeded)
        ));

        let entries = base.join("entries");
        fs::create_dir(&entries).unwrap();
        let payload = base.join("payload");
        fs::write(&payload, b"outside").unwrap();
        let entry = entries.join("item");
        symlink(&payload, &entry).unwrap();
        assert!(matches!(
            bounded_directory_inventory(&entries, limits),
            Err(Error::UnsafeFileType(_))
        ));
        fs::remove_file(&entry).unwrap();
        fs::hard_link(&payload, &entry).unwrap();
        assert!(matches!(
            bounded_directory_inventory(&entries, limits),
            Err(Error::MultipleLinks(_))
        ));
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn private_directory_under_search_only_ancestor() {
        use std::os::unix::process::CommandExt;

        let mut command = std::process::Command::new(std::env::current_exe().unwrap());
        command.args([
            "--ignored",
            "--exact",
            concat!(module_path!(), "::search_only_ancestor_subprocess")
                .strip_prefix(concat!(env!("CARGO_CRATE_NAME"), "::"))
                .unwrap(),
        ]);
        if geteuid().as_raw() == 0 {
            command.uid(65534).gid(65534);
        }
        let output = command.output().unwrap();
        let stdout = String::from_utf8_lossy(&output.stdout);
        assert!(
            output.status.success() && stdout.contains("1 passed;"),
            "{}\n{}",
            stdout,
            String::from_utf8_lossy(&output.stderr)
        );
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    #[ignore = "invoked without root directory-read privileges by the parent test"]
    fn search_only_ancestor_subprocess() {
        assert_ne!(geteuid().as_raw(), 0);
        let temporary = tempfile::tempdir().unwrap();
        let root = temporary.path().canonicalize().unwrap();
        let ancestor = root.join("search-only");
        fs::create_dir(&ancestor).unwrap();
        let app = ancestor.join("app");
        fs::create_dir(&app).unwrap();
        let path = app.join("private");
        PrivateDirectory::create(&path).unwrap();
        let alias = ancestor.join("alias");
        symlink(&path, &alias).unwrap();
        fs::set_permissions(&ancestor, fs::Permissions::from_mode(0o111)).unwrap();

        let cannot_list = fs::read_dir(&ancestor).is_err();
        let result = PrivateDirectory::create(&path).and_then(|directory| directory.sync());
        let alias_result = validate_directory_path(&alias);

        // Restore access before assertions so the temporary tree can be removed.
        fs::set_permissions(&ancestor, fs::Permissions::from_mode(0o700)).unwrap();
        assert!(cannot_list);
        result.unwrap();
        assert!(alias_result.is_err());
    }
}
