# Runs an `ar -M` (MRI script) merge of static archives. Invoked at build time
# with -DAR=<ar executable> -DSCRIPT=<mri script>.
execute_process(
    COMMAND "${AR}" -M
    INPUT_FILE "${SCRIPT}"
    RESULT_VARIABLE HV_KMP_AR_RESULT)
if(NOT HV_KMP_AR_RESULT EQUAL 0)
    message(FATAL_ERROR "ar archive merge failed (${HV_KMP_AR_RESULT})")
endif()
