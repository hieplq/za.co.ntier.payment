package za.co.ntier.payment.process;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;

import org.compiere.model.MBPBankAccount;
import org.compiere.model.MBPartner;
import org.compiere.model.MPaySelection;
import org.compiere.model.MPaySelectionCheck;
import org.compiere.model.MPaySelectionLine;
import org.compiere.model.MProcessPara;
import org.compiere.model.X_C_Order;
import org.compiere.process.ProcessInfoParameter;
import org.compiere.process.SvrProcess;
import org.compiere.util.AdempiereUserError;

/**
 * MQA override of core org.compiere.process.PaySelectionCreateCheck.
 * Same logic, except the "not found" error identifies the vendor as
 * <Search Key>_<Vendor Name> instead of just the vendor name.
 * Point the "Create Prepared Payments" AD_Process.Classname at this class
 * instead of editing the core class.
 */
@org.adempiere.base.annotation.Process(name="za.co.ntier.payment.process.PaySelectionCreateCheckMQA")
public class PaySelectionCreateCheckMQA extends SvrProcess
{
	/**	Target Payment Rule			*/
	private String		p_PaymentRule = null;
	/**	Payment Selection			*/
	private int			p_C_PaySelection_ID = 0;
	/** one payment per invoice */
	private boolean							p_onepaymentPerInvoice	= false;
	/** The checks					*/
	private ArrayList<MPaySelectionCheck>	m_list = new ArrayList<MPaySelectionCheck>();

	@Override
	protected void prepare()
	{
		ProcessInfoParameter[] para = getParameter();
		for (int i = 0; i < para.length; i++)
		{
			String name = para[i].getParameterName();
			if (para[i].getParameter() == null)
				;
			else if (name.equals("PaymentRule"))
				p_PaymentRule = (String)para[i].getParameter();
			else if (name.equalsIgnoreCase(MPaySelection.COLUMNNAME_IsOnePaymentPerInvoice))
				p_onepaymentPerInvoice = para[i].getParameterAsBoolean();
			else
				MProcessPara.validateUnknownParameter(getProcessInfo().getAD_Process_ID(), para[i]);
		}
		p_C_PaySelection_ID = getRecord_ID();
		if (p_PaymentRule != null && p_PaymentRule.equals(X_C_Order.PAYMENTRULE_DirectDebit))
			p_PaymentRule = null;
	}	//	prepare

	@Override
	protected String doIt () throws Exception
	{
		if (log.isLoggable(Level.INFO)) log.info ("C_PaySelection_ID=" + p_C_PaySelection_ID
			+ ", PaymentRule=" + p_PaymentRule);

		MPaySelection psel = new MPaySelection (getCtx(), p_C_PaySelection_ID, get_TrxName());
		if (psel.get_ID() == 0)
			throw new IllegalArgumentException("Not found C_PaySelection_ID=" + p_C_PaySelection_ID);
		if (psel.isProcessed())
			throw new IllegalArgumentException("@Processed@");
		//
		MPaySelectionLine[] lines = psel.getLines(false);

		// Validate every vendor's bank account before creating any checks, so all
		// invalid vendors are reported together instead of stopping at the first one.
		validateBankAccounts(lines);

		for (int i = 0; i < lines.length; i++)
		{
			MPaySelectionLine line = lines[i];
			if (!line.isActive() || line.isProcessed())
				continue;
			createCheck (line);
		}
		//
		psel.setProcessed(true);
		psel.saveEx();

		StringBuilder msgreturn = new StringBuilder("@C_PaySelectionCheck_ID@ - #").append(m_list.size());
		return msgreturn.toString();
	}	//	doIt

	/**
	 * Validates every line's vendor has a usable bank account before any
	 * MPaySelectionCheck is created/saved, so all invalid vendors are reported
	 * together in one error instead of stopping at the first one encountered.
	 */
	private void validateBankAccounts(MPaySelectionLine[] lines) throws Exception
	{
		List<Integer> invalidBPartners = new ArrayList<>();
		Set<Integer> checkedBPartners = new HashSet<>();

		for (MPaySelectionLine line : lines)
		{
			if (!line.isActive() || line.isProcessed())
				continue;

			int C_BPartner_ID = line.getInvoice().getC_BPartner_ID();
			if (!checkedBPartners.add(C_BPartner_ID))
				continue;

			String PaymentRule = line.getPaymentRule();
			if (p_PaymentRule != null && !X_C_Order.PAYMENTRULE_DirectDebit.equals(PaymentRule))
				PaymentRule = p_PaymentRule;

			MPaySelectionCheck check = new MPaySelectionCheck(line, PaymentRule);
			if (!check.isValid() || (check.isDirect() && !hasApprovedBankAccount(check.getC_BPartner_ID())))
				invalidBPartners.add(C_BPartner_ID);
		}

		if (!invalidBPartners.isEmpty())
		{
			// One log entry per vendor - the error dialog renders each as its own line.
			// These land on this process's own ProcessInfo; when run nested (from
			// PaymentSelectionManualProcess) that caller copies them onto the ProcessInfo
			// the dialog is actually built from - see runProcessGeneratePayment's caller.
			for (Integer C_BPartner_ID : invalidBPartners)
			{
				MBPartner bp = MBPartner.get(getCtx(), C_BPartner_ID);
				addLog("Invalid Bank Account: " + bp.getValue() + "_" + bp.getName());
			}
			throw new AdempiereUserError("Invalid Bank Account");
		}
	}	//	validateBankAccounts

	/**
	 * 	Create Check from line
	 *	@param line
	 *	@throws Exception for invalid bank accounts
	 */
	private void createCheck (MPaySelectionLine line) throws Exception
	{
		if (!p_onepaymentPerInvoice)
		{
			// Try to find one
			for (int i = 0; i < m_list.size(); i++)
			{
				MPaySelectionCheck check = (MPaySelectionCheck) m_list.get(i);
				// Add to existing
				if (check.getC_BPartner_ID() == line.getInvoice().getC_BPartner_ID())
				{
					check.addLine(line);
					if (!check.save())
						throw new IllegalStateException("Cannot save MPaySelectionCheck");
					line.setC_PaySelectionCheck_ID(check.getC_PaySelectionCheck_ID());
					line.setProcessed(true);
					if (!line.save())
						throw new IllegalStateException("Cannot save MPaySelectionLine");
					return;
				}
			}
		}
		//	Create new
		String PaymentRule = line.getPaymentRule();
		if (p_PaymentRule != null)
		{
			if (!X_C_Order.PAYMENTRULE_DirectDebit.equals(PaymentRule))
				PaymentRule = p_PaymentRule;
		}
		MPaySelectionCheck check = new MPaySelectionCheck(line, PaymentRule);
		if (!check.isValid() || (check.isDirect() && !hasApprovedBankAccount(check.getC_BPartner_ID())))
		{
			int C_BPartner_ID = check.getC_BPartner_ID();
			MBPartner bp = MBPartner.get(getCtx(), C_BPartner_ID);
			StringBuilder msg = new StringBuilder("Invalid Bank Account: ").append(bp.getValue()).append("_").append(bp.getName());
			throw new AdempiereUserError(msg.toString());
		}
		if (!check.save())
			throw new IllegalStateException("Cannot save MPaySelectionCheck");
		line.setC_PaySelectionCheck_ID(check.getC_PaySelectionCheck_ID());
		line.setProcessed(true);
		if (!line.save())
			throw new IllegalStateException("Cannot save MPaySelectionLine");
		m_list.add(check);
	}	//	createCheck

	/**
	 * A vendor's bank account is approved for payment when it has a branch number
	 * and ZZ_Approve is set. Mirrors the same criteria used by the Payments Export
	 * (EftStandardBankDomesticExport.buildEftSbdDetail), so an unapproved account is
	 * caught here instead of only failing later at export time.
	 */
	private boolean hasApprovedBankAccount(int C_BPartner_ID)
	{
		MBPBankAccount[] bankAccounts = MBPBankAccount.getOfBPartner(getCtx(), C_BPartner_ID);
		for (MBPBankAccount account : bankAccounts)
		{
			String branchNum = account.get_ValueAsString("ZZ_Branch_Number");
			if (branchNum != null)
				branchNum = branchNum.trim();
			if (branchNum != null && !branchNum.isEmpty() && account.get_ValueAsBoolean("ZZ_Approve"))
				return true;
		}
		return false;
	}	//	hasApprovedBankAccount

}	//	PaySelectionCreateCheckMQA
