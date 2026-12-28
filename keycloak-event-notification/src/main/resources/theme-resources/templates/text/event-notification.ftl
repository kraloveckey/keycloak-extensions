<#ftl output_format="plainText">
${msg("eventNotificationIntro", realmName, total, urgentCount)}

${msg("eventNotificationSummary")}:
<#list summary as line>
  ${line}
</#list>

<#list entries as entry>
<#if entry.urgent>[${msg("eventNotificationUrgent")}] </#if>${entry.time}  ${entry.action}
  ${msg("eventNotificationTarget")}: ${entry.target}
  ${msg("eventNotificationActor")}: ${entry.actor}<#if entry.ipAddress?has_content>, ${entry.ipAddress}</#if>
<#if entry.details?has_content>
  ${msg("eventNotificationData")}: ${entry.details}
</#if>

</#list>
<#if (hidden > 0)>
${msg("eventNotificationHidden", hidden)}
</#if>
