using System;
using System.Collections.Generic;
using SMBLibrary;
using SMBLibrary.Server;

// Optional, ephemeral writable share. Never map these names to a host filesystem.
class Scratch : INTFileStore {
    const NTStatus Ok = NTStatus.STATUS_SUCCESS, No = NTStatus.STATUS_ACCESS_DENIED;
    const NTStatus Unsupported = NTStatus.STATUS_NOT_SUPPORTED;
    static readonly DateTime Date = new DateTime(2026,1,1,0,0,0,DateTimeKind.Utc);
    sealed class Node {
        public string Name;
        public bool Directory;
        public long Id;
        public System.IO.MemoryStream Data = new System.IO.MemoryStream();
        public FileAttributes Attr { get { return Directory ? FileAttributes.Directory : FileAttributes.Normal; } }
    }
    sealed class Handle {
        public Node Entry;
        public bool Delete;
    }
    readonly Dictionary<string,Node> items = new Dictionary<string,Node>(StringComparer.OrdinalIgnoreCase);
    long next = 1;
    public Scratch() { items.Add("",new Node { Name="", Directory=true, Id=next++ }); }
    static string Parent(string path) {
        int slash = path.LastIndexOf('\\');
        return slash < 0 ? "" : path.Substring(0,slash);
    }

    public NTStatus CreateFile(out object handle, out FileStatus status, string path, AccessMask access,
        FileAttributes attr, ShareAccess share, CreateDisposition disposition, CreateOptions options, SecurityContext context) {
        lock(items) {
            path = path.Trim('\\');
            handle = null;
            status = FileStatus.FILE_DOES_NOT_EXIST;
            Node entry;
            if (items.TryGetValue(path, out entry)) {
                if (disposition == CreateDisposition.FILE_CREATE) return NTStatus.STATUS_OBJECT_NAME_COLLISION;
                if (disposition != CreateDisposition.FILE_OPEN) return No;
                status = FileStatus.FILE_OPENED;
            } else {
                if (disposition != CreateDisposition.FILE_CREATE) return NTStatus.STATUS_OBJECT_NAME_NOT_FOUND;
                if (items.Count >= 256 || path.Length > 1024 || !items.ContainsKey(Parent(path))) return No;
                entry = new Node { Name=path, Directory=(options & CreateOptions.FILE_DIRECTORY_FILE)!=0, Id=next++ };
                items.Add(path,entry);
                Changed(path);
                status = FileStatus.FILE_CREATED;
            }
            handle = new Handle { Entry=entry };
            return Ok;
        }
    }

    public NTStatus CloseFile(object handle) {
        lock(items) {
            var h = (Handle)handle;
            if (h.Delete && items.Remove(h.Entry.Name)) Changed(h.Entry.Name);
            return Ok;
        }
    }

    public NTStatus ReadFile(out byte[] data, object handle, long offset, int maxCount) {
        lock(items) {
            var n = ((Handle)handle).Entry;
            data = new byte[0];
            if (n.Directory || offset < 0 || offset >= n.Data.Length) return NTStatus.STATUS_END_OF_FILE;
            data = new byte[(int)Math.Min(n.Data.Length-offset, maxCount)];
            n.Data.Position = offset;
            n.Data.Read(data,0,data.Length);
            return Ok;
        }
    }

    public NTStatus WriteFile(out int n,object h,long at,byte[] buf) {
        lock(items) {
            var f = ((Handle)h).Entry;
            n = 0;
            if (f.Directory || at < 0 || at > 32*1024*1024 - buf.Length) return No;
            long total = 0;
            foreach (var e in items.Values) total += e.Data.Length;
            if (total + Math.Max(0,at+buf.Length-f.Data.Length) > 64*1024*1024) return No;
            f.Data.Position = at;
            f.Data.Write(buf,0,buf.Length);
            n = buf.Length;
            return Ok;
        }
    }

    public NTStatus GetFileInformation(out FileInformation result, object handle, FileInformationClass kind) {
        var n = ((Handle)handle).Entry;
        var info = new FileAllInformation();
        info.BasicInformation.FileAttributes = n.Attr;
        info.BasicInformation.CreationTime = info.BasicInformation.ChangeTime = new SetFileTime(Date);
        info.BasicInformation.LastAccessTime = info.BasicInformation.LastWriteTime = new SetFileTime(Date);
        info.StandardInformation.Directory = n.Directory;
        info.StandardInformation.AllocationSize = info.StandardInformation.EndOfFile = n.Data.Length;
        info.StandardInformation.NumberOfLinks = 1;
        info.InternalInformation.IndexNumber = n.Id;
        info.NameInformation.FileName = "\\"+n.Name;
        info.AccessInformation.AccessFlags = AccessMask.GENERIC_ALL;
        switch (kind) {
            case FileInformationClass.FileNetworkOpenInformation:
                result = new FileNetworkOpenInformation { CreationTime=Date, ChangeTime=Date, LastAccessTime=Date,
                    LastWriteTime=Date, AllocationSize=n.Data.Length, EndOfFile=n.Data.Length,
                    FileAttributes=n.Attr }; break;
            case FileInformationClass.FileAllInformation: result = info; break;
            case FileInformationClass.FileBasicInformation: result = info.BasicInformation; break;
            case FileInformationClass.FileStandardInformation: result = info.StandardInformation; break;
            case FileInformationClass.FileInternalInformation: result = info.InternalInformation; break;
            case FileInformationClass.FileNameInformation: result = info.NameInformation; break;
            default: result = null; return NTStatus.STATUS_INVALID_INFO_CLASS;
        }
        return Ok;
    }

    public NTStatus QueryDirectory(out List<QueryDirectoryFileInformation> result, object h, string name, FileInformationClass kind) {
        lock(items) {
            string parent = ((Handle)h).Entry.Name;
            result = new List<QueryDirectoryFileInformation>();
            if (kind != FileInformationClass.FileIdBothDirectoryInformation) return Unsupported;
            foreach (var e in items.Values) {
                if (e.Name == "" || Parent(e.Name) != parent) continue;
                result.Add(new FileIdBothDirectoryInformation {
                    FileName=e.Name.Substring(e.Name.LastIndexOf('\\')+1), ShortName="",
                    FileId=(ulong)e.Id, CreationTime=Date, LastWriteTime=Date, ChangeTime=Date, LastAccessTime=Date,
                    FileAttributes=e.Attr, AllocationSize=e.Data.Length, EndOfFile=e.Data.Length });
            }
            return Ok;
        }
    }

    public NTStatus SetFileInformation(object h,FileInformation info) {
        lock(items) {
            var handle = (Handle)h;
            var src = handle.Entry;
            if (src.Name == "") return No;
            var del = info as FileDispositionInformation;
            if (del != null) {
                foreach (var e in items.Values)
                    if (Parent(e.Name) == src.Name) return NTStatus.STATUS_DIRECTORY_NOT_EMPTY;
                handle.Delete = del.DeletePending;
                return Ok;
            }
            var rename = info as FileRenameInformationType2;
            if (rename == null || rename.ReplaceIfExists) return No;
            var dest = rename.FileName.Trim('\\');
            if (items.ContainsKey(dest)) return NTStatus.STATUS_OBJECT_NAME_COLLISION;
            if (!items.ContainsKey(Parent(dest))) return No;
            string old = src.Name;
            foreach (var e in new List<Node>(items.Values)) {
                if (e == src || e.Name.StartsWith(old+"\\",StringComparison.OrdinalIgnoreCase)) {
                    items.Remove(e.Name);
                    e.Name = dest + e.Name.Substring(old.Length);
                    items.Add(e.Name,e);
                }
            }
            Changed(old);
            Changed(dest);
            return Ok;
        }
    }
    public NTStatus SetFileSystemInformation(FileSystemInformation info){return No;}
    public NTStatus SetSecurityInformation(object h,SecurityInformation si,SecurityDescriptor sd){return No;}
    public NTStatus FlushFileBuffers(object h){return Ok;}
    public NTStatus LockFile(object h,long at,long len,bool exclusive){return Unsupported;}
    public NTStatus UnlockFile(object h,long at,long len){return Unsupported;}
    public NTStatus GetFileSystemInformation(out FileSystemInformation r, FileSystemInformationClass k){r=null;return Unsupported;}
    public NTStatus GetSecurityInformation(out SecurityDescriptor r,object h,SecurityInformation i){r=null;return Unsupported;}
    // "watch" supports one-shot notifications. "quiet" accepts them but drops events.
    // Other paths deliberately exercise fallback polling on the same session.
    sealed class Subscription {
        public OnNotifyChangeCompleted Done;
        public object Context;
    }
    readonly List<Subscription> waiting = new List<Subscription>();
    int subscriptions;
    public NTStatus NotifyChange(out object req,object h,NotifyChangeFilter f,bool watch,int len,OnNotifyChangeCompleted cb,object context) {
        lock(items) {
            req=null;
            if (((Handle)h).Entry.Name == "quiet" && !watch) {
                const string key = @"quiet\armed.txt";
                items[key] = new Node { Name=key, Id=next++ };
                req = new Subscription { Done=cb, Context=context };
                return NTStatus.STATUS_PENDING;
            }
            if (((Handle)h).Entry.Name != "watch" || watch) return Unsupported;
            var subscription = new Subscription { Done=cb, Context=context };
            req=subscription;
            waiting.Add(subscription);
            string marker = @"watch\subscription-" + (++subscriptions) + ".txt";
            if (subscriptions <= 8) items.Add(marker, new Node { Name=marker, Id=next++ });
            return NTStatus.STATUS_PENDING;
        }
    }
    void Changed(string path) {
        if (Parent(path) != "watch" || waiting.Count == 0) return;
        byte[] name = System.Text.Encoding.Unicode.GetBytes(path.Substring(path.LastIndexOf('\\')+1));
        byte[] data = new byte[12+name.Length];
        BitConverter.GetBytes(1).CopyTo(data,4);
        BitConverter.GetBytes(name.Length).CopyTo(data,8);
        name.CopyTo(data,12);
        foreach (var value in waiting) {
            var subscription = value;
            System.Threading.ThreadPool.QueueUserWorkItem(delegate {
                try { subscription.Done(Ok,data,subscription.Context); } catch (System.IO.IOException) {}
            });
        }
        waiting.Clear();
    }
    public NTStatus Cancel(object req) {
        lock(items) {
            if (!waiting.Remove(req as Subscription)) return Unsupported;
            return Ok;
        }
    }
    public NTStatus DeviceIOControl(object h,uint code,byte[] input,out byte[] output,int max){output=null;return Unsupported;}
}
