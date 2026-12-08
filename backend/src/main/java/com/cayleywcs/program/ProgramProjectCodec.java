package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.common.exception.WcsException;
import java.io.*;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.*;

/** One tree produces the executable WCS API calls and the portable step description. */
public final class ProgramProjectCodec {
    private ProgramProjectCodec() { }
    public static String javascript(Map<String,Object> definition) {
        validate(definition);
        var out=new StringBuilder("'use strict';\n// Generated from steps.xml. Edit SCRIPT nodes in the program editor.\n");
        var root=taskRoot(definition);
        if(root!=null) {
            var fields=encode(rootFields(root)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.append("// TASK ").append(Base64.getEncoder().encodeToString(fields)).append('\n');
        }
        out.append("module.exports = async function program(wcs) {\n");
        emit(executableNodes(definition),out,1);return out.append("};\n").toString();
    }
    private static void emit(List<Map<String,Object>> list,StringBuilder out,int depth) {
        for(var node:list) {
            var data=new TreeMap<>(node);data.remove("children");data.remove("branches");
            String pad="  ".repeat(depth);
            out.append(pad).append("await wcs.step(").append(encode(data)).append(", async () => {\n");
            emit(nodes(node.getOrDefault("children",List.of())),out,depth+1);
            out.append(pad).append("}, [\n");
            for(var b:nodes(node.getOrDefault("branches",List.of()))) {
                var meta=new TreeMap<>(b);meta.remove("children");meta.remove("branches");
                out.append(pad).append("  {node: ").append(encode(meta)).append(", run: async () => {\n");
                emit(nodes(b.getOrDefault("children",List.of())),out,depth+2);
                out.append(pad).append("  }},\n");
            }
            out.append(pad).append("]);\n");
        }
    }
    public static String xml(String main,List<Map<String,Object>> programs) {
        try {
            var doc=factory().newDocumentBuilder().newDocument();var root=doc.createElement("WcsProject");doc.appendChild(root);
            boolean hasTask=programs.stream().anyMatch(p->taskRoot(object(p.get("definition")))!=null);
            root.setAttribute("schema",hasTask?"2":"1");root.setAttribute("main",main);
            for(var p:programs) {
                var program=doc.createElement("Program");root.appendChild(program);
                program.setAttribute("id",text(p,"id"));program.setAttribute("name",text(p,"name"));
                var params=doc.createElement("Parameters");program.appendChild(params);
                for(var param:nodes(p.getOrDefault("parameters",List.of()))) {
                    var item=doc.createElement("Parameter");params.appendChild(item);item.setAttribute("name",text(param,"name"));item.setAttribute("type",text(param,"value_type"));
                    item.setTextContent(encode(param.get("value")));
                }
                var steps=doc.createElement("Steps");program.appendChild(steps);writeNodes(doc,steps,nodes(object(p.get("definition")).get("nodes")));
            }
            var tf=TransformerFactory.newInstance();tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET,"");
            var transformer=tf.newTransformer();transformer.setOutputProperty(OutputKeys.ENCODING,"UTF-8");transformer.setOutputProperty(OutputKeys.INDENT,"yes");
            transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount","2");
            var out=new StringWriter();transformer.transform(new DOMSource(doc),new StreamResult(out));return out.toString();
        } catch(Exception e) {throw new WcsException(4223,"工程 XML 生成失败: "+e.getMessage());}
    }
    private static void writeNodes(Document doc,Element parent,List<Map<String,Object>> list) {
        for(var n:list) {
            var step=doc.createElement("Node");parent.appendChild(step);
            step.setAttribute("id",text(n,"id"));step.setAttribute("type",text(n,"type"));if(n.containsKey("label"))step.setAttribute("label",text(n,"label"));
            for(var entry:n.entrySet()) {
                if(Set.of("id","type","label").contains(entry.getKey()))continue;
                if(Set.of("children","branches").contains(entry.getKey())) {
                    var nested=doc.createElement(entry.getKey().equals("children")?"Children":"Branches");step.appendChild(nested);writeNodes(doc,nested,nodes(entry.getValue()));
                } else {var field=doc.createElement("Field");step.appendChild(field);field.setAttribute("name",entry.getKey());field.setTextContent(encode(entry.getValue()));}
            }
        }
    }
    private static DocumentBuilderFactory factory() throws Exception {
        var f=DocumentBuilderFactory.newInstance();f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);f.setFeature("http://xml.org/sax/features/external-general-entities",false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities",false);f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        f.setXIncludeAware(false);f.setExpandEntityReferences(false);return f;
    }
    public record Bundle(String main,List<Map<String,Object>> programs) { }
    public static Bundle parseXml(String source) {
        if(source.length()>1048576)throw new WcsException(4223,"工程 XML 超过1MiB");
        try {
            var builder=factory().newDocumentBuilder();builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler(){@Override public void fatalError(org.xml.sax.SAXParseException e)throws org.xml.sax.SAXException{throw e;}});
            var root=builder.parse(new org.xml.sax.InputSource(new StringReader(source))).getDocumentElement();
            boolean legacy="1".equals(root.getAttribute("schema"));
            if(!root.getTagName().equals("WcsProject") || !legacy && !"2".equals(root.getAttribute("schema")))throw new IllegalArgumentException("不支持的工程格式");
            var programs=new ArrayList<Map<String,Object>>();var ids=new HashSet<String>();
            for(var p:elements(root)) {
                if(!p.getTagName().equals("Program") || !ids.add(p.getAttribute("id")) || p.getAttribute("id").isBlank())throw new IllegalArgumentException("程序标识重复或缺失");
                var parameters=new ArrayList<Map<String,Object>>();var def=new LinkedHashMap<String,Object>();
                for(var section:elements(p))switch(section.getTagName()) {
                    case "Steps" -> {if(def.containsKey("nodes"))throw new IllegalArgumentException("重复步骤区");def.put("nodes",readNodes(section,0,legacy?32:33));}
                    case "Parameters" -> {for(var field:elements(section)){if(!field.getTagName().equals("Parameter"))throw new IllegalArgumentException("参数格式无效");var item=new LinkedHashMap<String,Object>();item.put("name",field.getAttribute("name"));item.put("value_type",field.getAttribute("type"));item.put("value",ProgramJson.parse(field.getTextContent()));parameters.add(item);}}
                    default -> throw new IllegalArgumentException("未知程序内容");
                }
                validate(def);
                if(legacy && taskRoot(def)!=null)throw new IllegalArgumentException("旧格式不能包含 TASK 根节点");
                programs.add(new LinkedHashMap<>(Map.of("id",p.getAttribute("id"),"name",p.getAttribute("name"),"definition",def,"parameters",parameters)));
                if(programs.size()>64)throw new IllegalArgumentException("子程序超过64个");
            }
            if(!ids.contains(root.getAttribute("main")))throw new IllegalArgumentException("主程序缺失");
            return new Bundle(root.getAttribute("main"),programs);
        } catch(WcsException e){throw e;}catch(Exception e){throw new WcsException(4223,"工程 XML 无效: "+e.getMessage());}
    }
    private static List<Map<String,Object>> readNodes(Element parent,int depth,int maxDepth) {
        if(depth>maxDepth)throw new WcsException(4223,"XML 节点嵌套过深");var result=new ArrayList<Map<String,Object>>();
        for(var item:elements(parent)) {
            if(!item.getTagName().equals("Node"))throw new WcsException(4223,"未知步骤元素");
            var node=new LinkedHashMap<String,Object>();node.put("id",item.getAttribute("id"));node.put("type",item.getAttribute("type"));if(item.hasAttribute("label"))node.put("label",item.getAttribute("label"));
            for(var field:elements(item)) {
                String key=switch(field.getTagName()){case "Children" -> "children";case "Branches" -> "branches";case "Field" -> field.getAttribute("name");default -> throw new WcsException(4223,"未知步骤字段");};
                if(node.containsKey(key)||key.isBlank()||Set.of("children","branches").contains(key)&&field.getTagName().equals("Field"))throw new WcsException(4223,"重复或无效步骤字段");
                node.put(key,field.getTagName().equals("Field")?ProgramJson.parse(field.getTextContent()):readNodes(field,depth+1,maxDepth));
            }
            result.add(node);
        }
        return result;
    }
    private static List<Element> elements(Element parent) {var result=new ArrayList<Element>();for(Node n=parent.getFirstChild();n!=null;n=n.getNextSibling())if(n instanceof Element e)result.add(e);return result;}
}
