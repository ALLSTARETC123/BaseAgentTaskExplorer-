package com.example.domain

import com.example.core.ChainConstants
import com.example.data.SettingsEntity
import com.example.data.SetupEntity
import org.json.JSONArray
import org.json.JSONObject

data class AgentCardValidation(
    val valid: Boolean,
    val issues: List<String>
)

object AgentCardBuilder {
    fun buildJson(
        settings: SettingsEntity,
        setups: List<SetupEntity>,
        smartAccountAddress: String
    ): String {
        val enabledSetups = setups.filter { it.enabled }
        val rawUrl = settings.agentCardUrl.trim()
        val publicHttpsUrl = rawUrl.takeIf {
            it.startsWith("https://") && !it.contains(".local", ignoreCase = true)
        }.orEmpty()

        val root = JSONObject()
        // A2A v1.0 Agent Card fields (camelCase)
        root.put("name", settings.agentName.ifBlank { "BaseAgent Node" })
        root.put("description", settings.agentDescription)
        root.put("version", "1.0.0")
        root.put("provider", JSONObject().apply {
            put("organization", settings.agentProvider.ifBlank { "BaseAgent Operator" })
            if (publicHttpsUrl.isNotEmpty()) {
                put("url", publicHttpsUrl)
            }
        })
        if (settings.agentImageUrl.isNotBlank()) {
            root.put("iconUrl", settings.agentImageUrl)
            root.put("image", settings.agentImageUrl)
        }
        root.put("capabilities", JSONObject().apply {
            put("streaming", false)
            put("pushNotifications", false)
            put("extendedAgentCard", false)
        })
        root.put("defaultInputModes", JSONArray().put("text/plain").put("application/json"))
        root.put("defaultOutputModes", JSONArray().put("text/markdown").put("application/json"))

        // Only include supportedInterfaces if a real public HTTPS endpoint is configured
        val interfaces = JSONArray()
        if (publicHttpsUrl.isNotEmpty()) {
            interfaces.put(JSONObject().apply {
                put("url", publicHttpsUrl.trimEnd('/') + "/a2a")
                put("protocolBinding", "JSONRPC")
                put("protocolVersion", "1.0")
            })
        }
        root.put("supportedInterfaces", interfaces)

        val skillsArray = JSONArray()
        for (setup in enabledSetups) {
            skillsArray.put(JSONObject().apply {
                put("id", setup.id)
                put("name", setup.name)
                put("description", "${setup.description} (delivered: ${setup.acceptedCount})")
                put("tags", JSONArray(setup.tagsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
                put("examples", JSONArray(setup.examplesCsv.split('|').map { it.trim() }.filter { it.isNotEmpty() }))
                put("inputModes", JSONArray().put("text/plain").put("application/json"))
                put("outputModes", JSONArray(setup.outputFormatsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
            })
        }
        root.put("skills", skillsArray)
        root.put("securitySchemes", JSONObject())

        // ERC-8004 registration-v1 fields
        root.put("type", "https://eips.ethereum.org/EIPS/eip-8004#registration-v1")
        root.put("active", !settings.killSwitch)
        val cleanWallet = ChainConstants.sanitizeEthAddress(smartAccountAddress)
        root.put("services", JSONArray().apply {
            if (publicHttpsUrl.isNotEmpty()) {
                put(JSONObject().apply {
                    put("name", "A2A")
                    put("endpoint", publicHttpsUrl)
                    put("version", "1.0")
                })
            }
            put(JSONObject().apply {
                put("name", "agentWallet")
                put(
                    "endpoint",
                    if (ChainConstants.isValidEthAddress(cleanWallet)) {
                        "${ChainConstants.CAIP2}:$cleanWallet"
                    } else {
                        "${ChainConstants.CAIP2}:unbound"
                    }
                )
            })
        })

        val registrations = JSONArray()
        if (settings.erc8004AgentId.isNotBlank()) {
            registrations.put(JSONObject().apply {
                put("agentId", settings.erc8004AgentId.trim())
                put("agentRegistry", "${ChainConstants.CAIP2}:${ChainConstants.ERC8004_IDENTITY_REGISTRY}")
            })
        }
        root.put("registrations", registrations)
        return root.toString(2)
    }

    fun validate(jsonString: String): AgentCardValidation {
        val issues = mutableListOf<String>()
        try {
            val obj = JSONObject(jsonString)
            for (field in listOf("name", "description", "version", "capabilities", "skills", "type", "services")) {
                if (!obj.has(field)) issues += "Missing required field: $field"
            }
            if (obj.optString("type") != "https://eips.ethereum.org/EIPS/eip-8004#registration-v1") {
                issues += "ERC-8004 type URI mismatch"
            }
            val skills = obj.optJSONArray("skills")
            if (skills == null || skills.length() == 0) {
                issues += "At least one enabled setup skill is required"
            }
            val services = obj.optJSONArray("services")
            if (services == null || services.length() == 0) {
                issues += "services[] must include at least one service entry"
            }
            val interfaces = obj.optJSONArray("supportedInterfaces")
            if (interfaces == null || interfaces.length() == 0) {
                issues += "Note: supportedInterfaces is empty until a public HTTPS A2A URL is configured"
            }
        } catch (e: Exception) {
            issues += "Invalid JSON: ${e.localizedMessage}"
        }
        val blocking = issues.filterNot { it.startsWith("Note:") }
        return AgentCardValidation(valid = blocking.isEmpty(), issues = issues)
    }
}
