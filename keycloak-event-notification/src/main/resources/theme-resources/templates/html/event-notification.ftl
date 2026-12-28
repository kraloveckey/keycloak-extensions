<#import "template.ftl" as layout>
<@layout.emailLayout>
<p>${msg("eventNotificationIntro", realmName, total, urgentCount)}</p>
<p><b>${msg("eventNotificationSummary")}</b></p>
<ul><#list summary as line><li>${line}</li></#list></ul>
<table cellpadding="6" style="border-collapse:collapse;font-family:sans-serif;font-size:13px">
<tr style="text-align:left;background:#f0f0f0">
<th>${msg("eventNotificationTime")}</th><th>${msg("eventNotificationAction")}</th><th>${msg("eventNotificationTarget")}</th><th>${msg("eventNotificationActor")}</th>
</tr>
<#list entries as entry>
<tr style="border-top:1px solid #d2d2d2;vertical-align:top<#if entry.urgent>;background:#fdecea</#if>">
<td style="white-space:nowrap">${entry.time}<#if entry.urgent><br><b style="color:#c9190b">${msg("eventNotificationUrgent")}</b></#if></td>
<td>${entry.action}</td>
<td>${entry.target}</td>
<td>${entry.actor}<#if entry.ipAddress?has_content><br>${entry.ipAddress}</#if></td>
</tr>
<#if entry.details?has_content>
<tr style="<#if entry.urgent>background:#fdecea</#if>"><td></td><td colspan="3" style="font-family:monospace;font-size:12px;word-break:break-all">${entry.details}</td></tr>
</#if>
</#list>
</table>
<#if (hidden > 0)><p>${msg("eventNotificationHidden", hidden)}</p></#if>
</@layout.emailLayout>
