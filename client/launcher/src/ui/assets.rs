use rust_embed::Embed;

#[derive(Embed)]
#[folder = "ui/"]
#[include = "index.html"]
#[include = "style.css"]
#[include = "app.js"]
#[include = "hero.jpg"]
pub struct UiAssets;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exactly_the_page_files_are_embedded() {
        for name in ["index.html", "style.css", "app.js", "hero.jpg"] {
            let file = UiAssets::get(name).unwrap_or_else(|| panic!("{name} is not embedded"));
            assert!(!file.data.is_empty(), "{name} is empty");
        }
        assert!(UiAssets::get("style2.css").is_none());
        assert_eq!(UiAssets::iter().count(), 4);
    }
}
