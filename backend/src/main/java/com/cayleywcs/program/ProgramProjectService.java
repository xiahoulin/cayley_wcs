package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.common.exception.WcsException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.*;

@Service
public class ProgramProjectService {
    private final ProgramRepository repository;
    private final ProgramProtocolExecutor protocols;
    private final TransactionTemplate transactions;
    private final Path root;
    public ProgramProjectService(ProgramRepository repository,ProgramProtocolExecutor protocols,org.springframework.transaction.PlatformTransactionManager manager,
            @Value("${cayleywcs.program.root:${user.home}/wcsdata/agv-script}") String root) {
        this.repository=repository;this.protocols=protocols;this.transactions=new TransactionTemplate(manager);this.root=Path.of(root).toAbsolutePath().normalize();
    }
    public synchronized void migrateExisting() {
        transactions.executeWithoutResult(status->{
            var tenants=new LinkedHashSet<Long>();
            for(var row:repository.allPrograms()) {
                long tenant=number(row.get("tenant_id"));tenants.add(tenant);
                if(row.get("project_path")==null) {
                    String name=text(row,"name").replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_").trim().replaceAll("[. ]+$","");
                    if(name.isBlank()||name.equals(".."))name="程序";
                    repository.projectPath(text(row,"id"),tenant,unique(tenant,"",name));
                }
            }
            for(long tenant:tenants)refresh(tenant);
        });
    }
    public Map<String,Object> view(Map<String,Object> row) {
        var result=new LinkedHashMap<>(row);result.remove("version");String path=text(row,"project_path");
        result.put("definition",withTaskRoot(object(row.get("definition"))));
        result.put("directory",parent(path));result.put("projectPath","~/wcsdata/agv-script/"+path);return result;
    }
    private static String parent(String path){int slash=path.lastIndexOf('/');return slash<0?"":path.substring(0,slash);}
    private String part(String value) {
        if(value.isBlank()||value.length()>160||value.matches(".*[\\\\/:*?\"<>|\\p{Cntrl}].*")||value.equals(".")||value.equals("..")||value.endsWith(".")||value.endsWith(" "))
            throw new WcsException(4223,"程序名/目录名不能包含路径符号、控制字符或末尾空格/点");
        return value;
    }
    private String relative(String path) {
        if(path.isEmpty())return "";
        if(path.length()>512 || path.split("/",-1).length>8)throw new WcsException(4223,"工程目录过长或超过8层");
        for(String p:path.split("/",-1))part(p);return path;
    }
    private Path base(long tenant)throws IOException {
        Files.createDirectories(root);if(Files.isSymbolicLink(root))throw new WcsException(4223,"工程根目录不能是符号链接");
        Path base=tenant==1?root:root.resolve("tenant-"+tenant);Files.createDirectories(base);return base;
    }
    private Path resolve(long tenant,String relative)throws IOException {
        Path base=base(tenant),p=base;
        for(String segment:relative(relative).split("/"))if(!segment.isEmpty()){p=p.resolve(segment);if(Files.isSymbolicLink(p))throw new WcsException(4223,"工程路径不能包含符号链接");}
        if(!p.normalize().startsWith(base))throw new WcsException(4223,"目录越界");return p;
    }
    private String unique(long tenant,String directory,String requested) {
        part(requested);relative(directory);String candidate=requested;
        for(int i=0;i<1000;i++) {
            String path=(directory.isEmpty()?"":directory+"/")+candidate;
            boolean exists=repository.list(tenant).stream().anyMatch(p->path.equals(p.get("project_path")));
            try {exists|=Files.exists(resolve(tenant,path));}catch(IOException e){throw io(e);}
            if(!exists)return path;candidate=requested+" ("+(i+2)+")";
        }
        throw new WcsException(409,"同名工程过多，请换一个名称");
    }
    public synchronized Map<String,Object> directories(long tenant,Map<String,Object> request) {
        try {
            String path=relative(text(request,"path"));Path dir=resolve(tenant,path);
            if(!Files.isDirectory(dir)||Files.exists(dir.resolve("steps.xml")))throw new WcsException(4223,"请选择分类目录");
            String create=text(request,"create");if(!create.isBlank()){Path next=resolve(tenant,(path.isEmpty()?"":path+"/")+part(create));Files.createDirectory(next);}
            try(var stream=Files.list(dir)) {
                var dirs=stream.filter(p->Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)&&!Files.exists(p.resolve("steps.xml"))&&!p.getFileName().toString().startsWith(".")&&(tenant!=1||!p.getFileName().toString().matches("tenant-\\d+")))
                    .map(p->Map.of("name",p.getFileName().toString(),"path",(path.isEmpty()?"":path+"/")+p.getFileName())).sorted(Comparator.comparing(m->m.get("name"))).toList();
                return Map.of("root","~/wcsdata/agv-script","path",path,"directories",dirs);
            }
        }catch(IOException e){throw io(e);}
    }
    public synchronized Map<String,Object> save(long tenant,Map<String,Object> request) {
        var normalized=new LinkedHashMap<>(request);
        normalized.put("definition",withTaskRoot(object(request.get("definition"))));
        return transactions.execute(status->{
            String id=text(request,"id");Map<String,Object> old=id.isBlank()?Map.of():repository.program(id,tenant);
            boolean local="local".equals(text(request,"storage"));
            String name=part(text(request,"name").trim()),oldPath=text(old,"project_path");
            try {
                var row=local?repository.save(normalized,tenant):null;
                String path;
                if(local) {
                    // The browser owns the local folder; the runtime copy belongs to the program ID.
                    path=oldPath.isBlank()?".runtime/"+text(row,"id"):oldPath;
                } else {
                    String directory=relative(request.containsKey("directory")?text(request,"directory"):parent(oldPath));
                    path=!oldPath.isBlank()&&name.equals(text(old,"name"))&&directory.equals(parent(oldPath))
                        ?oldPath:(directory.isEmpty()?"":directory+"/")+name;
                }
                Path dir=resolve(tenant,parent(path));if(Files.exists(dir.resolve("steps.xml")))throw new WcsException(4223,"不能将工程保存到另一个工程内部");
                boolean own=path.equals(old.get("project_path"));
                if(!own&&(Files.exists(resolve(tenant,path))||repository.list(tenant).stream().anyMatch(p->path.equals(p.get("project_path")))))throw new WcsException(409,"该目录已有同名工程，请修改程序名或保存目录");
                if(row==null)row=repository.save(normalized,tenant);
                repository.projectPath(text(row,"id"),tenant,path);refresh(tenant);
                if(!text(old,"project_path").isBlank()&&!own)afterCommit(()->removeGenerated(tenant,text(old,"project_path")));
                return view(repository.program(text(row,"id"),tenant));
            }catch(IOException e){throw io(e);}
        });
    }
    public synchronized void parameter(long tenant,Map<String,Object> request,boolean delete) {
        transactions.executeWithoutResult(status->{String scope=text(request,"scopeId");if(delete)repository.deleteParameter(tenant,scope,text(request,"name"),number(request.get("version")));
            else repository.set(tenant,scope,text(request,"name"),text(request,"type"),request.get("value"),number(request.getOrDefault("version",0)));
            if(!scope.equals("system"))refresh(tenant);
        });
    }
    private List<Map<String,Object>> bundle(long tenant,String main) {
        var found=new LinkedHashMap<String,Map<String,Object>>();collect(tenant,main,found,new HashSet<>(),0);return new ArrayList<>(found.values());
    }
    private void collect(long tenant,String id,Map<String,Map<String,Object>> found,Set<String> visiting,int depth) {
        if(depth>16||!visiting.add(id))throw new WcsException(4223,"子程序循环引用或超过16层");
        if(found.containsKey(id)){visiting.remove(id);return;}
        var row=repository.program(id,tenant);var record=new LinkedHashMap<String,Object>();record.put("id",id);record.put("name",row.get("name"));record.put("definition",row.get("definition"));record.put("parameters",repository.parameters(tenant,id));found.put(id,record);
        for(var node:flatten(object(row.get("definition"))))if("CALL".equals(node.get("type"))&&!text(node,"programId").isBlank())collect(tenant,text(node,"programId"),found,visiting,depth+1);
        visiting.remove(id);
    }
    public synchronized void refresh(long tenant) {
        for(var row:repository.list(tenant)) {
            if(text(row,"project_path").isBlank())continue;
            var files=files(tenant,row);write(tenant,text(row,"project_path"),files);
        }
    }
    private Map<String,String> files(long tenant,Map<String,Object> row) {
        return Map.of("program.js",ProgramProjectCodec.javascript(object(row.get("definition"))),"steps.xml",ProgramProjectCodec.xml(text(row,"id"),bundle(tenant,text(row,"id"))));
    }
    public synchronized Map<String,Object> read(long tenant,String id) {
        var row=repository.program(id,tenant);verify(tenant,row);
        return Map.of("program",view(row),"files",files(tenant,row));
    }
    public synchronized String source(long tenant,Map<String,Object> row){verify(tenant,row);return ProgramProjectCodec.javascript(object(row.get("definition")));}

    /** Remove only this project's generated pair; other files in a shared classification directory are never removed. */
    public synchronized void deleteGeneratedFiles(long tenant,Map<String,Object> row) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("删除工程需要事务");
        String path=text(row,"project_path"),id=text(row,"id");
        if(path.isBlank())return;
        String first=path.split("/",2)[0];
        boolean privatePath=(".runtime/"+id).equals(path);
        if((first.equals(".runtime")&&!privatePath)||(tenant==1 && first.matches("tenant-\\d+")))
            throw new WcsException(409,"工程目录归属不一致，请核对后再删除");
        try {
            Path dir=resolve(tenant,path);
            if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return;
            Path expectedBase=root.toRealPath();
            if(tenant!=1)expectedBase=expectedBase.resolve("tenant-"+tenant);
            if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)||!dir.toRealPath().equals(expectedBase.resolve(path)))
                throw new WcsException(409,"工程目录不在所属租户的工程根目录中");
            var expected=files(tenant,row);
            var owned=new LinkedHashMap<Path,byte[]>();
            for(var file:expected.entrySet()) {
                Path target=dir.resolve(file.getKey());
                if(!Files.exists(target,LinkOption.NOFOLLOW_LINKS))continue;
                byte[] bytes=file.getValue().getBytes(StandardCharsets.UTF_8);
                if(!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS)||Files.size(target)!=bytes.length
                        ||!Arrays.equals(Files.readAllBytes(target),bytes))
                    throw new WcsException(409,"工程文件与保存的任务不一致，已保留文件，请核对后再删除");
                owned.put(target,bytes);
            }
            if(!privatePath && !owned.isEmpty() && !owned.containsKey(dir.resolve("steps.xml")))
                throw new WcsException(409,"工程缺少标识文件 steps.xml，无法确认文件归属");
            if(!privatePath && owned.isEmpty())return;
            var removed=new LinkedHashMap<Path,byte[]>();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                @Override public void afterCompletion(int status) {
                    if(status==STATUS_ROLLED_BACK)try {
                        Files.createDirectories(dir);
                        for(var entry:removed.entrySet())atomic(entry.getKey(),entry.getValue());
                    } catch(IOException ex){throw new IllegalStateException("删除工程文件回滚失败",ex);}
                }
            });
            for(var entry:owned.entrySet()){Files.delete(entry.getKey());removed.put(entry.getKey(),entry.getValue());}
            try{Files.delete(dir);}catch(DirectoryNotEmptyException ignored){/* keep unrelated user files */}
        }catch(IOException e){throw io(e);}
    }
    private void verify(long tenant,Map<String,Object> row) {
        try {Path dir=resolve(tenant,text(row,"project_path"));for(var file:files(tenant,row).entrySet())if(Files.isSymbolicLink(dir.resolve(file.getKey()))||!Files.readString(dir.resolve(file.getKey())).equals(file.getValue()))throw new WcsException(409,"工程文件与步骤不一致，请重新保存或导入配对的 JS/XML 工程");}
        catch(IOException e){throw io(e);}
    }
    private void write(long tenant,String path,Map<String,String> files) {
        try {
            Path dir=resolve(tenant,path);Files.createDirectories(dir);var before=new LinkedHashMap<Path,byte[]>();
            for(String file:files.keySet()){Path p=dir.resolve(file);if(Files.isSymbolicLink(p))throw new WcsException(4223,"工程文件不能是符号链接");before.put(p,Files.exists(p)?Files.readAllBytes(p):null);}
            if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void afterCompletion(int status){if(status!=STATUS_COMMITTED)restore(before,dir);}});
            try {for(var file:files.entrySet()) {Path p=dir.resolve(file.getKey());byte[] bytes=file.getValue().getBytes(StandardCharsets.UTF_8);if(!Arrays.equals(before.get(p),bytes))atomic(p,bytes);}}
            catch(Exception e){restore(before,dir);throw e;}
        }catch(IOException e){throw io(e);}
    }
    private static void atomic(Path target,byte[] value)throws IOException {Path temp=Files.createTempFile(target.getParent(),".wcs-",".tmp");try{Files.write(temp,value);Files.move(temp,target,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}finally{Files.deleteIfExists(temp);}}
    private static void restore(Map<Path,byte[]> files,Path dir){try{for(var entry:files.entrySet())if(entry.getValue()==null)Files.deleteIfExists(entry.getKey());else atomic(entry.getKey(),entry.getValue());try{Files.delete(dir);}catch(DirectoryNotEmptyException ignored){}}catch(IOException e){throw new IllegalStateException("工程回滚失败",e);}}
    private static void afterCommit(Runnable work){TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void afterCommit(){work.run();}});}
    private void removeGenerated(long tenant,String path){try{Path dir=resolve(tenant,path);for(String file:List.of("program.js","steps.xml"))Files.deleteIfExists(dir.resolve(file));try{Files.delete(dir);}catch(DirectoryNotEmptyException ignored){}}catch(IOException e){throw io(e);}}
    public synchronized Map<String,Object> exportProject(long tenant,String id) {
        var row=repository.program(id,tenant);verify(tenant,row);
        try {var out=new ByteArrayOutputStream();try(var zip=new ZipOutputStream(out,StandardCharsets.UTF_8)){for(var f:files(tenant,row).entrySet()){zip.putNextEntry(new ZipEntry(text(row,"name")+"/"+f.getKey()));zip.write(f.getValue().getBytes(StandardCharsets.UTF_8));zip.closeEntry();}}return Map.of("name",text(row,"name")+".zip","content",Base64.getEncoder().encodeToString(out.toByteArray()));}
        catch(IOException e){throw io(e);}
    }
    public synchronized Map<String,Object> importProject(long tenant,Map<String,Object> request) {
        var input=new LinkedHashMap<String,String>();
        if(request.containsKey("archive")) {
            try {String archive=text(request,"archive");if(archive.length()>4000000)throw new WcsException(4223,"工程压缩包过大");
                try(var zip=new ZipInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(archive)),StandardCharsets.UTF_8)) {for(ZipEntry e;(e=zip.getNextEntry())!=null;){if(e.isDirectory())continue;byte[] bytes=zip.readNBytes(1048577);if(bytes.length>1048576)throw new WcsException(4223,"工程文件超过1MiB");putFile(input,e.getName(),new String(bytes,StandardCharsets.UTF_8));}}
            }catch(IOException|IllegalArgumentException e){throw new WcsException(4223,"工程 ZIP 无效");}
        } else for(var file:nodes(request.get("files")))putFile(input,text(file,"path"),text(file,"content"));
        if(input.size()!=2||!input.containsKey("program.js")||!input.containsKey("steps.xml"))throw new WcsException(4223,"请选择同一工程的 program.js 和 steps.xml，或导入工程 ZIP");
        var bundle=ProgramProjectCodec.parseXml(input.get("steps.xml"));var main=bundle.programs().stream().filter(p->bundle.main().equals(p.get("id"))).findFirst().orElseThrow();
        if(!ProgramProjectCodec.javascript(object(main.get("definition"))).equals(input.get("program.js").replace("\r\n","\n")))throw new WcsException(4223,"JS 与 XML 步骤不匹配，请导入同一次保存的工程文件");
        return transactions.execute(status->{
            String directory=relative(text(request,"directory"));var mapping=new LinkedHashMap<String,String>();for(var p:bundle.programs())mapping.put(text(p,"id"),UUID.randomUUID().toString());
            for(var p:bundle.programs()) {
                var def=withTaskRoot(object(p.get("definition")));
                var task=taskRoot(def);
                task.remove("ownerAppId");
                task.remove("protocolAppId");
                task.remove("protocolId");
                for(var n:flatten(def)) {
                    if("CALL".equals(n.get("type"))&&!text(n,"programId").isBlank()){String replacement=mapping.get(text(n,"programId"));if(replacement==null)throw new WcsException(4223,"导入工程缺少被引用的子程序");n.put("programId",replacement);}
                    if("PROTOCOL".equals(n.get("type")))protocols.validateNode(n,tenant);
                }
                String oldId=text(p,"id"),path=unique(tenant,directory,part(text(p,"name"))),name=path.substring(path.lastIndexOf('/')+1);
                String savedId=mapping.get(oldId);repository.createProgram(savedId,tenant,name,def);repository.projectPath(savedId,tenant,path);p.put("savedId",savedId);
            }
            for(var p:bundle.programs()) {
                for(var param:nodes(p.get("parameters")))repository.set(tenant,text(p,"savedId"),text(param,"name"),text(param,"value_type"),param.get("value"),0);
            }
            refresh(tenant);return view(repository.program(mapping.get(bundle.main()),tenant));
        });
    }
    private static void putFile(Map<String,String> files,String path,String content) {
        if(path.contains("\\")||path.startsWith("/")||Arrays.asList(path.split("/",-1)).contains("..")||content.length()>1048576)throw new WcsException(4223,"工程路径或文件大小无效");
        String name=path.substring(path.lastIndexOf('/')+1);if(!Set.of("program.js","steps.xml").contains(name)||files.putIfAbsent(name,content)!=null)throw new WcsException(4223,"请选择单个完整工程");
    }
    private static WcsException io(Exception e){return new WcsException(4223,"工程文件操作失败: "+e.getMessage());}
}
