<#macro display>
    <title>${pageName}</title>
    <style>
        .navigation .guides-link {
            color: inherit;
            font-size: .9rem;
            margin-inline-start: .75rem;
        }
    </style>
    <@template_cmd name="pathToRoot">
    <link href="${pathToRoot}images/logo-icon.svg" rel="icon" type="image/svg">
    <script src="${pathToRoot}../assets/theme.js"></script>
    </@template_cmd>
</#macro>
