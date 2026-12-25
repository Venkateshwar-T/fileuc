//! Pure-Rust, zero-extra-dependency DOCX → self-contained styled HTML converter.
//!
//! Designed for fast, offline, high-fidelity PDF rendering through Android's
//! hardened offscreen WebView (and safe previewing anywhere).
//!
//! Security guarantees:
//! - Bounded zip decompression limits (protects against zip-bomb OOM).
//! - Strict HTML/attribute escaping for all document text and metadata.
//! - Zero `<script>` tags, zero external subresources loaded automatically.
//! - Embedded `word/media/*` images inlined as `data:` URIs with strict size caps.

use base64::{engine::general_purpose::STANDARD, Engine as _};
use fileuc_types::ConvertError;
use std::collections::HashMap;
use std::fmt::Write as _;
use std::io::Read;
use std::path::Path;
use zip::ZipArchive;

const MAX_XML_BYTES: u64 = 12 * 1024 * 1024;
const MAX_SINGLE_IMAGE_BYTES: u64 = 4 * 1024 * 1024;
const MAX_TOTAL_IMAGE_BYTES: u64 = 12 * 1024 * 1024;

#[derive(Default, Clone)]
struct RunStyle {
    bold: bool,
    italic: bool,
    underline: bool,
    strike: bool,
    superscript: bool,
    subscript: bool,
    color: Option<String>,
    highlight: Option<String>,
    size_pt: Option<f32>,
    font: Option<String>,
}

#[derive(Default, Clone)]
struct ParaStyle {
    style_id: Option<String>,
    align: Option<&'static str>,
    space_before_pt: Option<f32>,
    space_after_pt: Option<f32>,
    line_height: Option<f32>,
    indent_left_pt: Option<f32>,
    indent_first_pt: Option<f32>,
    shading: Option<String>,
    bottom_border: Option<String>,
    num_id: Option<String>,
    num_level: usize,
    page_break_before: bool,
    run: RunStyle,
}

#[derive(Default, Clone)]
struct RelTarget {
    target: String,
    is_image: bool,
}

/// Converts a `.docx` file to a self-contained styled HTML string.
pub fn docx_to_html(src: &Path) -> Result<String, ConvertError> {
    if !src.exists() {
        return Err(ConvertError::SourceNotFound(src.to_string_lossy().to_string()));
    }
    let file = std::fs::File::open(src)
        .map_err(|e| ConvertError::IoError(format!("Failed to open DOCX: {e}")))?;
    let mut zip = ZipArchive::new(file)
        .map_err(|e| ConvertError::ConverterError(format!("Invalid DOCX archive: {e}")))?;

    let doc_xml = read_zip_string(&mut zip, "word/document.xml", MAX_XML_BYTES)?
        .ok_or_else(|| ConvertError::ConverterError("DOCX missing word/document.xml".into()))?;
    let styles_xml = read_zip_string(&mut zip, "word/styles.xml", MAX_XML_BYTES).ok().flatten();
    let rels_xml = read_zip_string(&mut zip, "word/_rels/document.xml.rels", MAX_XML_BYTES)
        .ok()
        .flatten();
    let numbering_xml = read_zip_string(&mut zip, "word/numbering.xml", MAX_XML_BYTES)
        .ok()
        .flatten();

    let rels = rels_xml.as_deref().map(parse_rels).unwrap_or_default();
    let styles = styles_xml.as_deref().map(parse_styles).unwrap_or_default();
    let num_is_ordered = numbering_xml
        .as_deref()
        .map(parse_numbering)
        .unwrap_or_default();

    // Preload referenced images with strict total RAM cap
    let mut image_data_uris: HashMap<String, String> = HashMap::new();
    let mut total_img_bytes = 0u64;
    for (rid, rel) in &rels {
        if !rel.is_image {
            continue;
        }
        let clean = normalize_word_target(&rel.target);
        if let Some(mime) = image_mime_for_path(&clean) {
            if total_img_bytes >= MAX_TOTAL_IMAGE_BYTES {
                break;
            }
            let remaining = (MAX_TOTAL_IMAGE_BYTES - total_img_bytes).min(MAX_SINGLE_IMAGE_BYTES);
            if let Ok(Some(bytes)) = read_zip_bytes(&mut zip, &clean, remaining) {
                total_img_bytes += bytes.len() as u64;
                let uri = format!("data:{mime};base64,{}", STANDARD.encode(&bytes));
                image_data_uris.insert(rid.clone(), uri);
            }
        }
    }

    let body_xml = extract_tag_inner(&doc_xml, "w:body").unwrap_or(&doc_xml);
    let nodes = parse_xml_nodes(body_xml);

    let mut html_body = String::with_capacity(doc_xml.len().min(512 * 1024));
    let mut ctx = RenderCtx {
        styles: &styles,
        rels: &rels,
        images: &image_data_uris,
        num_is_ordered: &num_is_ordered,
        open_list: None,
    };

    for node in &nodes {
        match node.name.as_str() {
            "w:p" => ctx.render_paragraph(node, &mut html_body, false),
            "w:tbl" => {
                ctx.close_list(&mut html_body);
                ctx.render_table(node, &mut html_body);
            }
            _ => {}
        }
    }
    ctx.close_list(&mut html_body);

    let title = src
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Document");
    let mut out = String::with_capacity(html_body.len() + 2048);
    let _ = write!(
        out,
        r#"<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>{}</title>
<style>
  @page{{size:A4;margin:16mm}}
  *{{box-sizing:border-box}}
  html,body{{margin:0;padding:0;background:#ffffff;color:#1a1a1f;font-family:"Liberation Sans","Roboto","Segoe UI",Arial,sans-serif;font-size:10.5pt;line-height:1.45;-webkit-font-smoothing:antialiased}}
  .doc{{width:100%;max-width:794px;margin:0 auto;padding:52px 58px}}
  h1,h2,h3,h4,h5,h6{{margin:14pt 0 5pt;line-height:1.25;color:#111118;font-weight:700;page-break-after:avoid}}
  h1.doc-title{{font-size:22pt;margin-top:0;letter-spacing:-0.02em}}
  p.doc-subtitle{{font-size:12.5pt;color:#555562;margin-top:-2pt;margin-bottom:10pt}}
  h1{{font-size:17pt}}
  h2{{font-size:14pt}}
  h3{{font-size:12pt}}
  h4{{font-size:11pt}}
  h5,h6{{font-size:10.5pt;color:#33333d}}
  p{{margin:0 0 6pt;orphans:2;widows:2;word-wrap:break-word}}
  ul,ol{{margin:3pt 0 7pt 20pt;padding:0}}
  li{{margin:2pt 0;word-wrap:break-word}}
  table{{width:100%;border-collapse:collapse;margin:8pt 0 12pt;font-size:9.8pt;table-layout:auto}}
  th,td{{border:0.75pt solid #cbd0d9;padding:5pt 7pt;vertical-align:top;word-wrap:break-word}}
  th{{background:#f3f4f8;font-weight:700;text-align:left}}
  img{{max-width:100%;height:auto;display:inline-block;margin:4pt 0;page-break-inside:avoid}}
  a{{color:#4338ca;text-decoration:underline}}
  .page-break{{page-break-before:always;break-before:page;height:0;margin:0;padding:0}}
  .spacer{{min-height:8pt}}
</style>
</head>
<body>
<div class="doc">
{}
</div>
</body>
</html>"#,
        escape_html(title),
        html_body
    );

    Ok(out)
}

/// Converts a `.docx` file and writes the resulting styled HTML directly to `out_html_path`.
pub fn docx_to_html_file(src: &Path, out_html_path: &Path) -> Result<(), ConvertError> {
    let html = docx_to_html(src)?;
    if let Some(parent) = out_html_path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    std::fs::write(out_html_path, html.as_bytes())
        .map_err(|e| ConvertError::IoError(format!("Failed to write HTML: {e}")))
}

struct RenderCtx<'a> {
    styles: &'a HashMap<String, ParaStyle>,
    rels: &'a HashMap<String, RelTarget>,
    images: &'a HashMap<String, String>,
    num_is_ordered: &'a HashMap<String, bool>,
    open_list: Option<(&'static str, String)>, // ("ul"|"ol", numId)
}

impl<'a> RenderCtx<'a> {
    fn close_list(&mut self, out: &mut String) {
        if let Some((tag, _)) = self.open_list.take() {
            let _ = write!(out, "</{tag}>");
        }
    }

    fn render_paragraph(&mut self, p_node: &XmlNode, out: &mut String, inside_cell: bool) {
        let mut pstyle = ParaStyle::default();
        if let Some(ppr) = p_node.child("w:pPr") {
            let parsed_p = parse_ppr(ppr);
            if let Some(ref sid) = parsed_p.style_id {
                if let Some(base) = self.styles.get(sid) {
                    pstyle = merge_para_style(base, &parsed_p);
                } else {
                    pstyle = parsed_p;
                }
            } else {
                pstyle = parsed_p;
            }
        }

        if pstyle.page_break_before && !inside_cell {
            self.close_list(out);
            out.push_str(r#"<div class="page-break"></div>"#);
        }

        let mut inner = String::new();
        let mut has_visible_content = false;
        let mut has_page_break = false;

        for ch in &p_node.children {
            match ch.name.as_str() {
                "w:r" => {
                    let (frag, pb, vis) = self.render_run(ch, &pstyle.run);
                    inner.push_str(&frag);
                    if pb {
                        has_page_break = true;
                    }
                    if vis {
                        has_visible_content = true;
                    }
                }
                "w:hyperlink" => {
                    let rid = ch.attr("r:id").unwrap_or("");
                    let href = self
                        .rels
                        .get(rid)
                        .filter(|r| !r.is_image)
                        .map(|r| r.target.as_str())
                        .filter(|u| is_safe_href(u));
                    let mut link_inner = String::new();
                    for sub in &ch.children {
                        if sub.name == "w:r" {
                            let (frag, _, vis) = self.render_run(sub, &pstyle.run);
                            link_inner.push_str(&frag);
                            if vis {
                                has_visible_content = true;
                            }
                        }
                    }
                    if let Some(safe_url) = href {
                        let _ = write!(
                            out_or_inner(&mut inner),
                            r#"<a href="{}">{}</a>"#,
                            escape_attr(safe_url),
                            link_inner
                        );
                    } else {
                        inner.push_str(&link_inner);
                    }
                }
                "w:ins" | "w:smartTag" | "w:sdt" => {
                    for sub in &ch.children {
                        if sub.name == "w:r" {
                            let (frag, pb, vis) = self.render_run(sub, &pstyle.run);
                            inner.push_str(&frag);
                            has_page_break |= pb;
                            has_visible_content |= vis;
                        }
                    }
                }
                _ => {}
            }
        }

        if has_page_break && !has_visible_content && !inside_cell {
            self.close_list(out);
            out.push_str(r#"<div class="page-break"></div>"#);
            return;
        }

        if let Some(ref num_id) = pstyle.num_id {
            if !inside_cell {
                let ordered = self.num_is_ordered.get(num_id).copied().unwrap_or(false);
                let tag = if ordered { "ol" } else { "ul" };
                let same_list = matches!(&self.open_list, Some((t, id)) if *t == tag && id == num_id);
                if !same_list {
                    self.close_list(out);
                    let _ = write!(out, "<{tag}>");
                    self.open_list = Some((tag, num_id.clone()));
                }
                let style_attr = build_para_css(&pstyle, true);
                let extra_pad = if pstyle.num_level > 0 {
                    format!("margin-left:{}pt;", pstyle.num_level * 16)
                } else {
                    String::new()
                };
                let combined = format!("{style_attr}{extra_pad}");
                if combined.is_empty() {
                    let _ = write!(out, "<li>{inner}</li>");
                } else {
                    let _ = write!(out, r#"<li style="{}">{inner}</li>"#, escape_attr(&combined));
                }
                return;
            }
        }

        if !inside_cell {
            self.close_list(out);
        }

        let (tag, extra_class) = heading_tag_for_style(pstyle.style_id.as_deref());
        let css = build_para_css(&pstyle, false);
        let class_attr = if !has_visible_content && tag == "p" {
            r#" class="spacer""#.to_string()
        } else if let Some(c) = extra_class {
            format!(r#" class="{c}""#)
        } else {
            String::new()
        };
        let style_attr = if css.is_empty() {
            String::new()
        } else {
            format!(r#" style="{}""#, escape_attr(&css))
        };
        if !has_visible_content && tag == "p" {
            inner.push_str("&nbsp;");
        }
        let _ = write!(out, "<{tag}{class_attr}{style_attr}>{inner}</{tag}>");
    }

    fn render_run(&self, r_node: &XmlNode, base: &RunStyle) -> (String, bool, bool) {
        let style = if let Some(rpr) = r_node.child("w:rPr") {
            merge_run_style(base, &parse_rpr(rpr))
        } else {
            base.clone()
        };

        let mut raw = String::new();
        let mut has_page_break = false;
        let mut has_vis = false;

        for ch in &r_node.children {
            match ch.name.as_str() {
                "w:t" => {
                    let text = ch.text_content();
                    if !text.is_empty() {
                        has_vis = true;
                        raw.push_str(&escape_html(&text));
                    }
                }
                "w:tab" => {
                    raw.push_str("&emsp;&emsp;");
                }
                "w:br" => {
                    if ch.attr("w:type") == Some("page") {
                        has_page_break = true;
                    } else {
                        raw.push_str("<br>");
                    }
                }
                "w:drawing" | "w:pict" => {
                    if let Some(uri) = find_embedded_image_uri(ch, self.images) {
                        has_vis = true;
                        let _ = write!(raw, r#"<img src="{}" alt="">"#, escape_attr(uri));
                    }
                }
                _ => {}
            }
        }

        if raw.is_empty() {
            return (raw, has_page_break, has_vis);
        }

        let mut css = String::new();
        if style.bold {
            css.push_str("font-weight:700;");
        }
        if style.italic {
            css.push_str("font-style:italic;");
        }
        let mut deco = Vec::new();
        if style.underline {
            deco.push("underline");
        }
        if style.strike {
            deco.push("line-through");
        }
        if !deco.is_empty() {
            let _ = write!(css, "text-decoration:{};", deco.join(" "));
        }
        if let Some(ref c) = style.color {
            let _ = write!(css, "color:#{c};");
        }
        if let Some(ref bg) = style.highlight {
            let _ = write!(css, "background-color:{bg};padding:0 1pt;");
        }
        if let Some(sz) = style.size_pt {
            let _ = write!(css, "font-size:{sz:.1}pt;");
        }
        if let Some(ref f) = style.font {
            let _ = write!(css, "font-family:'{}',sans-serif;", escape_css_font(f));
        }

        let mut wrapped = if css.is_empty() {
            raw
        } else {
            format!(r#"<span style="{}">{raw}</span>"#, escape_attr(&css))
        };
        if style.superscript {
            wrapped = format!("<sup>{wrapped}</sup>");
        } else if style.subscript {
            wrapped = format!("<sub>{wrapped}</sub>");
        }
        (wrapped, has_page_break, has_vis)
    }

    fn render_table(&mut self, tbl_node: &XmlNode, out: &mut String) {
        out.push_str("<table>");
        let rows: Vec<&XmlNode> = tbl_node.children.iter().filter(|n| n.name == "w:tr").collect();
        for (row_idx, tr) in rows.iter().enumerate() {
            let is_header = tr
                .child("w:trPr")
                .and_then(|p| p.child("w:tblHeader"))
                .is_some();
            out.push_str("<tr>");
            let cell_tag = if is_header || (row_idx == 0 && rows.len() > 1 && row_looks_like_header(tr)) {
                "th"
            } else {
                "td"
            };
            for tc in tr.children.iter().filter(|n| n.name == "w:tc") {
                let mut attrs = String::new();
                let mut css = String::new();
                if let Some(tcpr) = tc.child("w:tcPr") {
                    if let Some(gs) = tcpr.child("w:gridSpan").and_then(|g| g.attr("w:val")) {
                        if let Ok(span) = gs.parse::<usize>() {
                            if span > 1 {
                                let _ = write!(attrs, r#" colspan="{span}""#);
                            }
                        }
                    }
                    if let Some(shd) = tcpr.child("w:shd").and_then(|s| s.attr("w:fill")) {
                        if let Some(hex) = clean_hex_color(shd) {
                            let _ = write!(css, "background-color:#{hex};");
                        }
                    }
                    if let Some(va) = tcpr.child("w:vAlign").and_then(|v| v.attr("w:val")) {
                        match va {
                            "center" => css.push_str("vertical-align:middle;"),
                            "bottom" => css.push_str("vertical-align:bottom;"),
                            _ => {}
                        }
                    }
                }
                if !css.is_empty() {
                    let _ = write!(attrs, r#" style="{}""#, escape_attr(&css));
                }
                let _ = write!(out, "<{cell_tag}{attrs}>");
                let mut cell_has_block = false;
                for ch in &tc.children {
                    match ch.name.as_str() {
                        "w:p" => {
                            cell_has_block = true;
                            self.render_paragraph(ch, out, true);
                        }
                        "w:tbl" => {
                            cell_has_block = true;
                            self.render_table(ch, out);
                        }
                        _ => {}
                    }
                }
                if !cell_has_block {
                    out.push_str("&nbsp;");
                }
                let _ = write!(out, "</{cell_tag}>");
            }
            out.push_str("</tr>");
        }
        out.push_str("</table>");
    }
}

fn out_or_inner(s: &mut String) -> &mut String {
    s
}

fn row_looks_like_header(tr: &XmlNode) -> bool {
    let cells: Vec<&XmlNode> = tr.children.iter().filter(|n| n.name == "w:tc").collect();
    if cells.is_empty() {
        return false;
    }
    cells.iter().any(|tc| {
        tc.child("w:tcPr")
            .and_then(|p| p.child("w:shd"))
            .and_then(|s| s.attr("w:fill"))
            .and_then(clean_hex_color)
            .is_some()
    })
}

fn heading_tag_for_style(style_id: Option<&str>) -> (&'static str, Option<&'static str>) {
    let Some(id) = style_id else {
        return ("p", None);
    };
    let low = id.to_ascii_lowercase();
    match low.as_str() {
        "title" => ("h1", Some("doc-title")),
        "subtitle" => ("p", Some("doc-subtitle")),
        "heading1" | "heading 1" | "h1" => ("h1", None),
        "heading2" | "heading 2" | "h2" => ("h2", None),
        "heading3" | "heading 3" | "h3" => ("h3", None),
        "heading4" | "heading 4" | "h4" => ("h4", None),
        "heading5" | "heading 5" | "h5" => ("h5", None),
        "heading6" | "heading 6" | "h6" => ("h6", None),
        _ => ("p", None),
    }
}

fn build_para_css(p: &ParaStyle, is_list: bool) -> String {
    let mut css = String::new();
    if let Some(align) = p.align {
        let _ = write!(css, "text-align:{align};");
    }
    if let Some(before) = p.space_before_pt {
        let _ = write!(css, "margin-top:{:.1}pt;", before.clamp(0.0, 72.0));
    }
    if let Some(after) = p.space_after_pt {
        let _ = write!(css, "margin-bottom:{:.1}pt;", after.clamp(0.0, 72.0));
    }
    if let Some(lh) = p.line_height {
        let _ = write!(css, "line-height:{:.2};", lh.clamp(1.0, 2.8));
    }
    if !is_list {
        if let Some(left) = p.indent_left_pt {
            let _ = write!(css, "padding-left:{:.1}pt;", left.clamp(0.0, 120.0));
        }
        if let Some(first) = p.indent_first_pt {
            let _ = write!(css, "text-indent:{:.1}pt;", first.clamp(-36.0, 72.0));
        }
    }
    if let Some(ref bg) = p.shading {
        let _ = write!(css, "background-color:#{bg};padding:4pt 6pt;border-radius:2pt;");
    }
    if let Some(ref b) = p.bottom_border {
        let _ = write!(css, "border-bottom:1pt solid #{b};padding-bottom:3pt;");
    }
    css
}

fn find_embedded_image_uri<'a>(node: &XmlNode, images: &'a HashMap<String, String>) -> Option<&'a str> {
    if node.name == "a:blip" {
        if let Some(rid) = node.attr("r:embed").or_else(|| node.attr("r:link")) {
            if let Some(u) = images.get(rid) {
                return Some(u.as_str());
            }
        }
    }
    if node.name == "v:imagedata" {
        if let Some(rid) = node.attr("r:id") {
            if let Some(u) = images.get(rid) {
                return Some(u.as_str());
            }
        }
    }
    for ch in &node.children {
        if let Some(u) = find_embedded_image_uri(ch, images) {
            return Some(u);
        }
    }
    None
}

fn parse_ppr(ppr: &XmlNode) -> ParaStyle {
    let mut ps = ParaStyle::default();
    if let Some(s) = ppr.child("w:pStyle").and_then(|n| n.attr("w:val")) {
        ps.style_id = Some(s.to_string());
    }
    if let Some(jc) = ppr.child("w:jc").and_then(|n| n.attr("w:val")) {
        ps.align = match jc {
            "center" => Some("center"),
            "right" | "end" => Some("right"),
            "both" | "distribute" => Some("justify"),
            "left" | "start" => Some("left"),
            _ => None,
        };
    }
    if let Some(sp) = ppr.child("w:spacing") {
        if let Some(b) = sp.attr("w:before").and_then(|v| v.parse::<f32>().ok()) {
            ps.space_before_pt = Some(b / 20.0);
        }
        if let Some(a) = sp.attr("w:after").and_then(|v| v.parse::<f32>().ok()) {
            ps.space_after_pt = Some(a / 20.0);
        }
        if let Some(l) = sp.attr("w:line").and_then(|v| v.parse::<f32>().ok()) {
            if sp.attr("w:lineRule").unwrap_or("auto") == "auto" {
                ps.line_height = Some(l / 240.0);
            }
        }
    }
    if let Some(ind) = ppr.child("w:ind") {
        if let Some(l) = ind.attr("w:left").or_else(|| ind.attr("w:start")).and_then(|v| v.parse::<f32>().ok()) {
            ps.indent_left_pt = Some(l / 20.0);
        }
        if let Some(fl) = ind.attr("w:firstLine").and_then(|v| v.parse::<f32>().ok()) {
            ps.indent_first_pt = Some(fl / 20.0);
        }
    }
    if let Some(shd) = ppr.child("w:shd").and_then(|n| n.attr("w:fill")) {
        ps.shading = clean_hex_color(shd);
    }
    if let Some(b) = ppr
        .child("w:pBdr")
        .and_then(|n| n.child("w:bottom"))
        .and_then(|n| n.attr("w:color"))
    {
        ps.bottom_border = clean_hex_color(b);
    }
    if let Some(npr) = ppr.child("w:numPr") {
        if let Some(id) = npr.child("w:numId").and_then(|n| n.attr("w:val")) {
            if id != "0" {
                ps.num_id = Some(id.to_string());
            }
        }
        if let Some(lvl) = npr
            .child("w:ilvl")
            .and_then(|n| n.attr("w:val"))
            .and_then(|v| v.parse::<usize>().ok())
        {
            ps.num_level = lvl.min(6);
        }
    }
    if ppr.child("w:pageBreakBefore").is_some_and(toggle_on) {
        ps.page_break_before = true;
    }
    if let Some(rpr) = ppr.child("w:rPr") {
        ps.run = parse_rpr(rpr);
    }
    ps
}

fn parse_rpr(rpr: &XmlNode) -> RunStyle {
    let mut rs = RunStyle::default();
    if let Some(b) = rpr.child("w:b") {
        rs.bold = toggle_on(b);
    }
    if let Some(i) = rpr.child("w:i") {
        rs.italic = toggle_on(i);
    }
    if let Some(u) = rpr.child("w:u") {
        rs.underline = u.attr("w:val").map(|v| v != "none").unwrap_or(true);
    }
    if let Some(s) = rpr.child("w:strike") {
        rs.strike = toggle_on(s);
    }
    if let Some(va) = rpr.child("w:vertAlign").and_then(|n| n.attr("w:val")) {
        rs.superscript = va == "superscript";
        rs.subscript = va == "subscript";
    }
    if let Some(c) = rpr.child("w:color").and_then(|n| n.attr("w:val")) {
        rs.color = clean_hex_color(c);
    }
    if let Some(h) = rpr.child("w:highlight").and_then(|n| n.attr("w:val")) {
        rs.highlight = highlight_to_css(h);
    }
    if let Some(sz) = rpr
        .child("w:sz")
        .and_then(|n| n.attr("w:val"))
        .and_then(|v| v.parse::<f32>().ok())
    {
        rs.size_pt = Some((sz / 2.0).clamp(6.0, 72.0));
    }
    if let Some(rf) = rpr.child("w:rFonts") {
        if let Some(f) = rf.attr("w:ascii").or_else(|| rf.attr("w:hAnsi")) {
            let cleaned = f.trim();
            if !cleaned.is_empty() && cleaned.len() <= 48 {
                rs.font = Some(cleaned.to_string());
            }
        }
    }
    rs
}

fn merge_para_style(base: &ParaStyle, over: &ParaStyle) -> ParaStyle {
    ParaStyle {
        style_id: over.style_id.clone().or_else(|| base.style_id.clone()),
        align: over.align.or(base.align),
        space_before_pt: over.space_before_pt.or(base.space_before_pt),
        space_after_pt: over.space_after_pt.or(base.space_after_pt),
        line_height: over.line_height.or(base.line_height),
        indent_left_pt: over.indent_left_pt.or(base.indent_left_pt),
        indent_first_pt: over.indent_first_pt.or(base.indent_first_pt),
        shading: over.shading.clone().or_else(|| base.shading.clone()),
        bottom_border: over.bottom_border.clone().or_else(|| base.bottom_border.clone()),
        num_id: over.num_id.clone().or_else(|| base.num_id.clone()),
        num_level: if over.num_id.is_some() { over.num_level } else { base.num_level },
        page_break_before: over.page_break_before || base.page_break_before,
        run: merge_run_style(&base.run, &over.run),
    }
}

fn merge_run_style(base: &RunStyle, over: &RunStyle) -> RunStyle {
    RunStyle {
        bold: over.bold || base.bold,
        italic: over.italic || base.italic,
        underline: over.underline || base.underline,
        strike: over.strike || base.strike,
        superscript: over.superscript || base.superscript,
        subscript: over.subscript || base.subscript,
        color: over.color.clone().or_else(|| base.color.clone()),
        highlight: over.highlight.clone().or_else(|| base.highlight.clone()),
        size_pt: over.size_pt.or(base.size_pt),
        font: over.font.clone().or_else(|| base.font.clone()),
    }
}

fn toggle_on(node: &XmlNode) -> bool {
    match node.attr("w:val") {
        None => true,
        Some(v) => !matches!(v.to_ascii_lowercase().as_str(), "0" | "false" | "off" | "none"),
    }
}

fn clean_hex_color(raw: &str) -> Option<String> {
    let s = raw.trim().trim_start_matches('#');
    if s.eq_ignore_ascii_case("auto") || s.eq_ignore_ascii_case("none") {
        return None;
    }
    if s.len() == 6 && s.bytes().all(|b| b.is_ascii_hexdigit()) {
        Some(s.to_ascii_lowercase())
    } else {
        None
    }
}

fn highlight_to_css(name: &str) -> Option<String> {
    let v = match name.to_ascii_lowercase().as_str() {
        "yellow" => "#fff59d",
        "green" => "#b9f6ca",
        "cyan" => "#b2ebf2",
        "magenta" => "#f8bbd0",
        "blue" => "#bbdefb",
        "red" => "#ffcdd2",
        "lightgray" | "lightGray" => "#e0e0e0",
        _ => return None,
    };
    Some(v.to_string())
}

fn parse_styles(xml: &str) -> HashMap<String, ParaStyle> {
    let mut map = HashMap::new();
    for node in parse_xml_nodes(extract_tag_inner(xml, "w:styles").unwrap_or(xml)) {
        if node.name != "w:style" {
            continue;
        }
        let Some(sid) = node.attr("w:styleId") else { continue };
        let mut ps = node.child("w:pPr").map(parse_ppr).unwrap_or_default();
        if let Some(rpr) = node.child("w:rPr") {
            ps.run = merge_run_style(&ps.run, &parse_rpr(rpr));
        }
        ps.style_id = Some(sid.to_string());
        map.insert(sid.to_string(), ps);
    }
    map
}

fn parse_rels(xml: &str) -> HashMap<String, RelTarget> {
    let mut map = HashMap::new();
    for node in parse_xml_nodes(extract_tag_inner(xml, "Relationships").unwrap_or(xml)) {
        if node.name != "Relationship" {
            continue;
        }
        let (Some(id), Some(target)) = (node.attr("Id"), node.attr("Target")) else {
            continue;
        };
        let rtype = node.attr("Type").unwrap_or("");
        let is_image = rtype.ends_with("/image");
        map.insert(
            id.to_string(),
            RelTarget {
                target: target.to_string(),
                is_image,
            },
        );
    }
    map
}

fn parse_numbering(xml: &str) -> HashMap<String, bool> {
    let mut abstract_ordered: HashMap<String, bool> = HashMap::new();
    let mut num_ordered: HashMap<String, bool> = HashMap::new();
    let inner = extract_tag_inner(xml, "w:numbering").unwrap_or(xml);
    let nodes = parse_xml_nodes(inner);
    for node in &nodes {
        if node.name == "w:abstractNum" {
            if let Some(aid) = node.attr("w:abstractNumId") {
                let fmt = node
                    .child("w:lvl")
                    .and_then(|l| l.child("w:numFmt"))
                    .and_then(|f| f.attr("w:val"))
                    .unwrap_or("bullet");
                abstract_ordered.insert(aid.to_string(), fmt != "bullet");
            }
        }
    }
    for node in &nodes {
        if node.name == "w:num" {
            if let (Some(nid), Some(aid)) = (
                node.attr("w:numId"),
                node.child("w:abstractNumId").and_then(|a| a.attr("w:val")),
            ) {
                let ord = abstract_ordered.get(aid).copied().unwrap_or(false);
                num_ordered.insert(nid.to_string(), ord);
            }
        }
    }
    num_ordered
}

fn normalize_word_target(target: &str) -> String {
    let t = target.trim().trim_start_matches('/').replace('\\', "/");
    if t.starts_with("word/") {
        t
    } else if let Some(rest) = t.strip_prefix("../") {
        rest.to_string()
    } else {
        format!("word/{t}")
    }
}

fn image_mime_for_path(path: &str) -> Option<&'static str> {
    let low = path.to_ascii_lowercase();
    if low.ends_with(".png") {
        Some("image/png")
    } else if low.ends_with(".jpg") || low.ends_with(".jpeg") {
        Some("image/jpeg")
    } else if low.ends_with(".webp") {
        Some("image/webp")
    } else if low.ends_with(".gif") {
        Some("image/gif")
    } else if low.ends_with(".bmp") {
        Some("image/bmp")
    } else {
        None
    }
}

fn is_safe_href(url: &str) -> bool {
    let low = url.trim().to_ascii_lowercase();
    low.starts_with("https://") || low.starts_with("http://") || low.starts_with("mailto:")
}

fn read_zip_string(
    zip: &mut ZipArchive<std::fs::File>,
    entry_name: &str,
    limit: u64,
) -> Result<Option<String>, ConvertError> {
    let Some(bytes) = read_zip_bytes(zip, entry_name, limit)? else {
        return Ok(None);
    };
    Ok(Some(String::from_utf8_lossy(&bytes).into_owned()))
}

fn read_zip_bytes(
    zip: &mut ZipArchive<std::fs::File>,
    entry_name: &str,
    limit: u64,
) -> Result<Option<Vec<u8>>, ConvertError> {
    let Ok(entry) = zip.by_name(entry_name) else {
        return Ok(None);
    };
    if entry.size() > limit {
        return Ok(None);
    }
    let mut buf = Vec::with_capacity(entry.size().min(128 * 1024) as usize);
    entry
        .take(limit + 1)
        .read_to_end(&mut buf)
        .map_err(|e| ConvertError::IoError(format!("Failed reading {entry_name}: {e}")))?;
    if buf.len() as u64 > limit {
        return Ok(None);
    }
    Ok(Some(buf))
}

fn extract_tag_inner<'a>(xml: &'a str, tag: &str) -> Option<&'a str> {
    let open = format!("<{tag}");
    let start_idx = xml.find(&open)?;
    let after_open = start_idx + open.len();
    let gt_rel = xml[after_open..].find('>')?;
    let content_start = after_open + gt_rel + 1;
    let close = format!("</{tag}>");
    let end_idx = xml.rfind(&close)?;
    if end_idx >= content_start {
        Some(&xml[content_start..end_idx])
    } else {
        None
    }
}

fn escape_html(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(c),
        }
    }
    out
}

fn escape_attr(s: &str) -> String {
    escape_html(s)
}

fn escape_css_font(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == ' ' || *c == '-' || *c == '_')
        .collect()
}

fn unescape_xml(s: &str) -> String {
    if !s.contains('&') {
        return s.to_string();
    }
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(amp) = rest.find('&') {
        out.push_str(&rest[..amp]);
        rest = &rest[amp + 1..];
        if let Some(semi) = rest.find(';') {
            let ent = &rest[..semi];
            match ent {
                "lt" => out.push('<'),
                "gt" => out.push('>'),
                "amp" => out.push('&'),
                "quot" => out.push('"'),
                "apos" => out.push('\''),
                _ if ent.starts_with("#x") || ent.starts_with("#X") => {
                    if let Ok(code) = u32::from_str_radix(&ent[2..], 16) {
                        if let Some(ch) = char::from_u32(code) {
                            out.push(ch);
                        }
                    }
                }
                _ if ent.starts_with('#') => {
                    if let Ok(code) = ent[1..].parse::<u32>() {
                        if let Some(ch) = char::from_u32(code) {
                            out.push(ch);
                        }
                    }
                }
                _ => {
                    out.push('&');
                    out.push_str(ent);
                    out.push(';');
                }
            }
            rest = &rest[semi + 1..];
        } else {
            out.push('&');
            break;
        }
    }
    out.push_str(rest);
    out
}

#[derive(Debug, Clone)]
struct XmlNode {
    name: String,
    attrs: Vec<(String, String)>,
    children: Vec<XmlNode>,
    text: String,
}

impl XmlNode {
    fn attr(&self, key: &str) -> Option<&str> {
        self.attrs.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str())
    }

    fn child(&self, name: &str) -> Option<&XmlNode> {
        self.children.iter().find(|c| c.name == name)
    }

    fn text_content(&self) -> String {
        if !self.text.is_empty() && self.children.is_empty() {
            return self.text.clone();
        }
        let mut s = self.text.clone();
        for ch in &self.children {
            s.push_str(&ch.text_content());
        }
        s
    }
}

/// Minimal, panic-free iterative XML parser tailored for OOXML documents.
fn parse_xml_nodes(input: &str) -> Vec<XmlNode> {
    let bytes = input.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    let mut stack: Vec<XmlNode> = vec![XmlNode {
        name: "__root__".into(),
        attrs: Vec::new(),
        children: Vec::new(),
        text: String::new(),
    }];

    while i < len {
        if bytes[i] == b'<' {
            // Skip comments / processing instructions / declarations
            if input[i..].starts_with("<!--") {
                if let Some(end) = input[i + 4..].find("-->") {
                    i += 4 + end + 3;
                    continue;
                }
                break;
            }
            if input[i..].starts_with("<?") {
                if let Some(end) = input[i + 2..].find("?>") {
                    i += 2 + end + 2;
                    continue;
                }
                break;
            }
            if input[i..].starts_with("<![CDATA[") {
                if let Some(end) = input[i + 9..].find("]]>") {
                    if let Some(top) = stack.last_mut() {
                        top.text.push_str(&input[i + 9..i + 9 + end]);
                    }
                    i += 9 + end + 3;
                    continue;
                }
                break;
            }

            let Some(gt_rel) = find_tag_end(&input[i + 1..]) else {
                break;
            };
            let raw_tag = input[i + 1..i + 1 + gt_rel].trim();
            i += gt_rel + 2;

            if let Some(close_name) = raw_tag.strip_prefix('/') {
                let target = close_name.trim();
                if stack.len() > 1 {
                    if let Some(pos) = stack.iter().rposition(|n| n.name == target) {
                        if pos >= 1 {
                            while stack.len() > pos {
                                if let Some(popped) = stack.pop() {
                                    if let Some(parent) = stack.last_mut() {
                                        parent.children.push(popped);
                                    }
                                }
                            }
                        }
                    }
                }
                continue;
            }

            let self_closing = raw_tag.ends_with('/');
            let body = if self_closing {
                raw_tag[..raw_tag.len() - 1].trim()
            } else {
                raw_tag
            };
            let (name, attrs) = parse_tag_name_and_attrs(body);
            if name.is_empty() {
                continue;
            }
            let node = XmlNode {
                name,
                attrs,
                children: Vec::new(),
                text: String::new(),
            };
            if self_closing {
                if let Some(parent) = stack.last_mut() {
                    parent.children.push(node);
                }
            } else {
                stack.push(node);
            }
        } else {
            let start = i;
            while i < len && bytes[i] != b'<' {
                i += 1;
            }
            if let Some(top) = stack.last_mut() {
                let decoded = unescape_xml(&input[start..i]);
                top.text.push_str(&decoded);
            }
        }
    }

    while stack.len() > 1 {
        if let Some(popped) = stack.pop() {
            if let Some(parent) = stack.last_mut() {
                parent.children.push(popped);
            }
        }
    }
    stack.pop().map(|r| r.children).unwrap_or_default()
}

fn find_tag_end(s: &str) -> Option<usize> {
    let mut quote: Option<char> = None;
    for (idx, ch) in s.char_indices() {
        match quote {
            Some(q) if ch == q => quote = None,
            Some(_) => {}
            None if ch == '"' || ch == '\'' => quote = Some(ch),
            None if ch == '>' => return Some(idx),
            None => {}
        }
    }
    None
}

fn parse_tag_name_and_attrs(body: &str) -> (String, Vec<(String, String)>) {
    let mut chars = body.char_indices().peekable();
    let mut name_end = body.len();
    while let Some((idx, ch)) = chars.peek().copied() {
        if ch.is_whitespace() {
            name_end = idx;
            break;
        }
        chars.next();
    }
    let name = body[..name_end].to_string();
    let mut attrs = Vec::new();
    let mut rest = &body[name_end..];

    while !rest.is_empty() {
        rest = rest.trim_start();
        if rest.is_empty() {
            break;
        }
        let Some(eq) = rest.find('=') else { break };
        let key = rest[..eq].trim().to_string();
        rest = rest[eq + 1..].trim_start();
        let Some(q) = rest.chars().next().filter(|c| *c == '"' || *c == '\'') else {
            break;
        };
        rest = &rest[q.len_utf8()..];
        let Some(end_q) = rest.find(q) else { break };
        let val = unescape_xml(&rest[..end_q]);
        rest = &rest[end_q + q.len_utf8()..];
        if !key.is_empty() {
            attrs.push((key, val));
        }
    }
    (name, attrs)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use zip::write::SimpleFileOptions;

    #[test]
    fn test_docx_to_html_formatting_table_and_xss_escape() {
        let dir = std::env::temp_dir().join(format!("fileuc_docx_html_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let docx_path = dir.join("sample.docx");
        let f = std::fs::File::create(&docx_path).unwrap();
        let mut zip = zip::ZipWriter::new(f);
        let opts = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);

        let doc_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    <w:p>
      <w:pPr><w:pStyle w:val="Heading1"/></w:pPr>
      <w:r><w:t>Quarterly Report</w:t></w:r>
    </w:p>
    <w:p>
      <w:r><w:rPr><w:b/><w:color w:val="1E40AF"/></w:rPr><w:t>Bold &lt;script&gt;alert(1)&lt;/script&gt;</w:t></w:r>
    </w:p>
    <w:tbl>
      <w:tr>
        <w:tc><w:tcPr><w:shd w:fill="EEF2FF"/></w:tcPr><w:p><w:r><w:t>Item</w:t></w:r></w:p></w:tc>
        <w:tc><w:tcPr><w:shd w:fill="EEF2FF"/></w:tcPr><w:p><w:r><w:t>Qty</w:t></w:r></w:p></w:tc>
      </w:tr>
      <w:tr>
        <w:tc><w:p><w:r><w:t>Alpha</w:t></w:r></w:p></w:tc>
        <w:tc><w:p><w:r><w:t>42</w:t></w:r></w:p></w:tc>
      </w:tr>
    </w:tbl>
  </w:body>
</w:document>"#;

        zip.start_file("word/document.xml", opts).unwrap();
        zip.write_all(doc_xml.as_bytes()).unwrap();
        zip.finish().unwrap();

        let html = docx_to_html(&docx_path).unwrap();
        let _ = std::fs::remove_dir_all(&dir);

        assert!(html.contains("<h1>"), "should render heading");
        assert!(html.contains("Quarterly Report"));
        assert!(html.contains("font-weight:700;"), "should preserve bold");
        assert!(html.contains("color:#1e40af;"), "should preserve color");
        assert!(html.contains("<table>"), "should render table");
        assert!(html.contains("<th"), "should detect shaded header row");
        assert!(html.contains("background-color:#eef2ff;"), "should preserve header cell shading");
        assert!(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), "must escape raw script tags");
        assert!(!html.contains("<script>"), "must never emit executable script tags");
    }
}
