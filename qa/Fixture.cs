// Test-only SMB server. The file store generates bytes and never opens a local path.
using System;
using System.Collections.Generic;
using System.Net;
using SMBLibrary;
using SMBLibrary.Server;
using SMBLibrary.Authentication.GSSAPI;
using SMBLibrary.Authentication.NTLM;

class Fixture : SMBServer {
    Fixture(SMBShareCollection shares, GSSProvider provider) : base(shares, provider) {}

    static void Main(string[] args) {
        string secret = Console.ReadLine();
        if (String.IsNullOrEmpty(secret) || secret.Length < 16) throw new ArgumentException();
        var provider = new IndependentNTLMAuthenticationProvider(
            user => String.Equals(user,"fixture",StringComparison.OrdinalIgnoreCase) ? secret : null);
        var share = new FileSystemShare("sample", new Data());
        share.AccessRequested += (s,e) => e.Allow = e.RequestedAccess == System.IO.FileAccess.Read;
        var list = new SMBShareCollection();
        list.Add(share);
        if (args.Length == 3 && args[2] == "scratch") {
            var scratch = new FileSystemShare("scratch", new Scratch());
            scratch.AccessRequested += (s,e) => e.Allow = true;
            list.Add(scratch);
        }
        var server = new Fixture(list, new GSSProvider(provider));
        if (Environment.GetEnvironmentVariable("DUOSHELF_FIXTURE_LOG") == "1") {
            server.LogEntryAdded += (s,e) => {
                if (e.Message.IndexOf("ReadFile") < 0 && e.Message.IndexOf("Read request") < 0)
                    Console.Error.WriteLine(e.Message);
            };
        }
        server.Start(IPAddress.Loopback, SMBTransportType.DirectTCPTransport,
            Int32.Parse(args[0]), false, true, args[1] == "3", TimeSpan.FromMinutes(3));
        Console.WriteLine("READY");
        try { Console.ReadLine(); }
        finally { server.Stop(); }
    }
}

class Data : INTFileStore {
    const NTStatus Ok = NTStatus.STATUS_SUCCESS, No = NTStatus.STATUS_ACCESS_DENIED;
    const NTStatus Unsupported = NTStatus.STATUS_NOT_SUPPORTED;
    static readonly DateTime Date = new DateTime(2026,1,1,0,0,0,DateTimeKind.Utc);
    static readonly string[] Names = { "", "资料", @"资料\DuoShelf-sample.bin", "DuoShelf-speed.bin", "DuoShelf-large.bin", "DuoShelf-empty.txt" };
    static readonly long[] Sizes = { 0,0,24*1024*1024+137,384*1024*1024+37,4294967296L+11003,0 };
    static readonly byte[] Bank = new byte[1048583];
    static Data() {
        for (int i=0; i<Bank.Length; i++) Bank[i] = (byte)((i * 37 + (i >> 7) + (i >> 14) * 29) & 255);
    }

    public NTStatus CreateFile(out object handle, out FileStatus status, string path, AccessMask access,
        FileAttributes attr, ShareAccess share, CreateDisposition disposition, CreateOptions options, SecurityContext context) {
        handle = null;
        status = FileStatus.FILE_DOES_NOT_EXIST;
        if (disposition != CreateDisposition.FILE_OPEN ||
            ((uint)access & 0x500D0116U) != 0) return No;
        int n = Array.FindIndex(Names, s => String.Equals(s,path.Trim('\\'),StringComparison.OrdinalIgnoreCase));
        if (n < 0) return NTStatus.STATUS_OBJECT_NAME_NOT_FOUND;
        handle = n;
        status = FileStatus.FILE_OPENED;
        return Ok;
    }
    public NTStatus CloseFile(object handle) { return Ok; }
    public NTStatus ReadFile(out byte[] data, object handle, long offset, int maxCount) {
        int n = (int)handle;
        data = new byte[0];
        if (n < 2 || offset < 0 || offset >= Sizes[n]) return NTStatus.STATUS_END_OF_FILE;
        data = new byte[(int)Math.Min(Sizes[n]-offset,maxCount)];
        int pos = 0;
        while (pos < data.Length) {
            int k = (int)((offset+pos) % Bank.Length);
            int count = Math.Min(Bank.Length - k, data.Length-pos);
            Buffer.BlockCopy(Bank,k,data,pos,count);
            pos += count;
        }
        return Ok;
    }
    public NTStatus GetFileInformation(out FileInformation result, object handle, FileInformationClass kind) {
        int n = (int)handle;
        var info = new FileAllInformation();
        info.BasicInformation.FileAttributes = n < 2 ? FileAttributes.Directory : FileAttributes.Normal;
        info.BasicInformation.CreationTime = info.BasicInformation.ChangeTime = new SetFileTime(Date);
        info.BasicInformation.LastAccessTime = info.BasicInformation.LastWriteTime = new SetFileTime(Date);
        info.StandardInformation.Directory = n < 2;
        info.StandardInformation.AllocationSize = info.StandardInformation.EndOfFile = Sizes[n];
        info.StandardInformation.NumberOfLinks = 1;
        info.InternalInformation.IndexNumber = n+1;
        info.NameInformation.FileName = "\\"+Names[n];
        info.AccessInformation.AccessFlags = AccessMask.GENERIC_READ;
        switch (kind) {
            case FileInformationClass.FileNetworkOpenInformation:
                result = new FileNetworkOpenInformation { CreationTime=Date, ChangeTime=Date, LastAccessTime=Date,
                    LastWriteTime=Date, AllocationSize=Sizes[n], EndOfFile=Sizes[n],
                    FileAttributes=info.BasicInformation.FileAttributes }; break;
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
        result = new List<QueryDirectoryFileInformation>();
        if (kind != FileInformationClass.FileIdBothDirectoryInformation) return Unsupported;
        foreach (int i in (int)h == 0 ? new int[] {1,3,4,5} : new int[] {2}) {
            result.Add(new FileIdBothDirectoryInformation {
                FileName=Names[i].Substring(Names[i].LastIndexOf('\\')+1), ShortName="",
                FileId=(ulong)i+1, CreationTime=Date, LastWriteTime=Date, ChangeTime=Date, LastAccessTime=Date,
                FileAttributes=i<2 ? FileAttributes.Directory : FileAttributes.Normal,
                AllocationSize=Sizes[i], EndOfFile=Sizes[i] });
        }
        return Ok;
    }
    public NTStatus WriteFile(out int n,object h,long at,byte[] buf){n=0; return No;}
    public NTStatus SetFileInformation(object h,FileInformation info){return No;}
    public NTStatus SetFileSystemInformation(FileSystemInformation info){return No;}
    public NTStatus SetSecurityInformation(object h,SecurityInformation si,SecurityDescriptor sd){return No;}
    public NTStatus FlushFileBuffers(object h){return Unsupported;}
    public NTStatus LockFile(object h,long at,long len,bool exclusive){return Unsupported;}
    public NTStatus UnlockFile(object h,long at,long len){return Unsupported;}
    public NTStatus GetFileSystemInformation(out FileSystemInformation r, FileSystemInformationClass k){r=null;return Unsupported;}
    public NTStatus GetSecurityInformation(out SecurityDescriptor r,object h,SecurityInformation i){r=null;return Unsupported;}
    public NTStatus NotifyChange(out object req,object h,NotifyChangeFilter f,bool watch,int len,OnNotifyChangeCompleted cb,object context){req=null;return Unsupported;}
    public NTStatus Cancel(object req){return Unsupported;}
    public NTStatus DeviceIOControl(object h,uint code,byte[] input,out byte[] output,int max){output=null;return Unsupported;}
}
