# No rules needed for either SDK (QA-33). The combined build (QA-31) keeps its entry class, which nothing in
# MainActivity references, so that R8 processes CarLinkPro's code too.
-keep class demo.consumer.BothSdks { *; }
